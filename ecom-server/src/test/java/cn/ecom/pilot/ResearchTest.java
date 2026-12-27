package cn.ecom.pilot;

import org.junit.jupiter.api.Test;
import java.time.LocalDate;
import java.math.BigDecimal;
import java.util.*;
import static org.assertj.core.api.Assertions.*;

class ResearchTest {
    private final LocalDate date=LocalDate.of(2026,12,1);
    private Map<String,String> quote() {
        return new HashMap<>(Map.of("price","30","purchase","8","freight_low","6","freight_high","6","fees","5",
                "after_sale","2","ad","5","target","3","currency","USD","purchase_currency","USD"));
    }
    @Test void reproducesDocumentExample() {
        var f=Research.forecast(quote(),date);
        assertThat(f.landedHigh()).isEqualByComparingTo("14.00");
        assertThat(f.breakEvenAd()).isEqualByComparingTo("9.00");
        assertThat(f.maxAd()).isEqualByComparingTo("6.00");
        assertThat(f.profitLow()).isEqualByComparingTo("4.00");
    }
    @Test void keepsOneSidedFreightAssumptionsAndMissingCosts() {
        var q=quote(); q.remove("freight_high");
        var f=Research.forecast(q,date);
        assertThat(f.profitHigh()).isEqualByComparingTo("4"); assertThat(f.profitLow()).isNull();
        assertThat(f.maxAd()).isNull(); assertThat(f.missing()).contains("物流及关税上限");
    }
    @Test void usesConservativeFreightAndConvertsOnlyDatedPurchaseCosts() {
        var q=quote(); q.put("purchase_currency","CNY"); q.put("purchase","50"); q.put("fx_rate","0.16");
        assertThat(Research.forecast(q,date).profitHigh()).isNull();
        q.put("fx_date","2026-11-20"); q.put("freight_high","7.234");
        var f=Research.forecast(q,date);
        assertThat(f.profitHigh()).isEqualByComparingTo("4.00"); assertThat(f.profitLow()).isEqualByComparingTo("2.77");
        assertThat(f.maxAd()).isEqualByComparingTo("4.76");
    }
    @Test void firstBatchUsesMoqAndRoundsAfterCurrencyConversionAndMultiplication() {
        var q=quote(); q.put("moq","100"); q.put("purchase_currency","CNY"); q.put("purchase","50");
        q.put("fx_rate","0.16009"); q.put("fx_date",date.toString()); q.put("freight_high","7.5");
        var first=Research.investment(q,date,null,null,new BigDecimal("2000"),"USD");
        assertThat(first.quantity()).isEqualTo(100);
        assertThat(first.purchaseTotal()).isEqualByComparingTo("800.45");
        assertThat(first.totalLow()).isEqualByComparingTo("1900.45");
        assertThat(first.totalHigh()).isEqualByComparingTo("2050.45"); assertThat(first.status()).isEqualTo("可能超出预算");
        var custom=Research.investment(q,date,120,new BigDecimal("75"),new BigDecimal("2000"),"USD");
        assertThat(custom.totalHigh()).isEqualByComparingTo("1935.54"); assertThat(custom.status()).isEqualTo("预算内");
        assertThatThrownBy(()->Research.investment(q,date,99,null,null,null)).hasMessageContaining("起订量");
        assertThat(Research.investment(q,date,null,null,BigDecimal.TEN,"EUR").status()).contains("币种");
    }
    @Test void missingCashInputsStayUnknownIndependentlyOfUnitMargin() {
        var q=quote(); q.put("moq","12"); q.remove("freight_high"); q.remove("fees");
        var i=Research.investment(q,date,null,null,BigDecimal.TEN,"USD");
        assertThat(i.totalHigh()).isNull(); assertThat(i.totalLow()).isEqualByComparingTo("228");
        assertThat(i.status()).isEqualTo("超出预算"); assertThat(i.missing()).containsExactly("物流及关税上限");
        q.put("purchase_currency","JPY"); q.put("fx_rate","0.01"); q.put("fx_date",date.plusDays(1).toString());
        q.remove("ad");
        i=Research.investment(q,date,null,null,null,null);
        assertThat(i.purchaseTotal()).isNull(); assertThat(i.totalLow()).isNull(); assertThat(i.adReserve()).isNull();
        assertThat(Research.forecast(quote(),date).marginLow()).isEqualByComparingTo("13.33");
    }
    @Test void incompleteObservationGroupsAndInvalidRefundFlagsAreRejected() {
        assertThatThrownBy(()->Materials.parse("OBSERVATION","business_date,sku,market,available_units\n2025-01-01,A,US,3","US")).hasMessageContaining("同组");
        assertThatThrownBy(()->Materials.parse("OBSERVATION","business_date,sku,market,feedback_sample,issue_count,issue_reason\n2025-01-01,A,US,3,4,尺寸","US")).hasMessageContaining("第 2 行");
        assertThatThrownBy(()->Materials.parse("SALES",OperationsTest.HEADER.strip()+",refunded\nO,A,US,USD,2025-01-01,2025-01-02T00:00:00Z,12,1,1,1,1,0,1,2","US")).hasMessageContaining("第 2 行");
    }
    @Test void duplicateQuoteIdentityAndMalformedRecordsAreRejected() {
        String header="sku,name,spec,market,currency,purchase_currency,moq,valid_until\n";
        String single="A,name,spec,US,USD,USD,1,2099-01-01\n";
        assertThatThrownBy(()->Materials.parse("QUOTE",header+single+single,"US")).hasMessageContaining("唯一");
        assertThatThrownBy(()->Materials.parse("QUOTE",header+single.replace("USD,1,","USD,-1,"),"US")).hasMessageContaining("第 2 行");
    }
    @Test void workbookAndCsvShareTheSameQuoteContract() throws Exception {
        try (var book=new org.apache.poi.xssf.usermodel.XSSFWorkbook();var bytes=new java.io.ByteArrayOutputStream()) {
            var sheet=book.createSheet("报价");
            var header=sheet.createRow(0);
            var fields=List.of("sku","name","spec","market","currency","purchase_currency","moq","valid_until","purchase");
            for (int i=0;i<fields.size();i++) header.createCell(i).setCellValue(fields.get(i));
            var row=sheet.createRow(1);
            var data=List.of("a","商品","六件套","US","USD","USD","12","2099-01-01");
            for (int i=0;i<data.size();i++) row.createCell(i).setCellValue(data.get(i));
            row.createCell(8).setCellValue(8.125);
            book.write(bytes);
            assertThat(Materials.parse("QUOTE",WorkbookInput.csv(bytes.toByteArray()),"US").getFirst())
                .containsEntry("purchase","8.125").containsEntry("spec","六件套");
        }
    }
}
