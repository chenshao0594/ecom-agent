package cn.ecom.pilot;

import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

class PayoutChecksTest {
    private static final String PREFIX="platform_shop_id,market,cycle_start,cycle_end,posted_on,payout_id,";
    private static final String ROW="s,US,2026-01-01,2026-01-07,2026-01-02,p,";
    @Test void duplicateReceiptsAndWrongCycleAreRejected() throws Exception {
        String csv=PREFIX+"receipt_id,currency,amount\n"+ROW+"r,USD,10\n";
        assertThatThrownBy(()->Materials.parse("BANK_BOOK",csv+ROW+"r,USD,5","US")).hasMessageContaining("重复");
        var credits=Materials.parse("BANK_BOOK",csv.replace("01-02","01-09")+ROW+"x,USD,3","US");
        var files=Materials.parse("PAYOUT_BOOK",PREFIX+"statement_id,transaction_id,currency,amount\n"
                +ROW+"A,1,USD,15\n"+ROW+"B,2,USD,-2","US");
        assertThat(PayoutChecks.match("s",files,credits).exceptions()).isZero();
        assertThatThrownBy(()->PayoutChecks.match("foreign",files,credits)).hasMessageContaining("店铺");
        var mismatch=Materials.parse("BANK_BOOK",csv.replace("01-07","01-09"),"US");
        assertThatThrownBy(()->PayoutChecks.match("s",files,mismatch)).hasMessageContaining("账期");
    }
}
