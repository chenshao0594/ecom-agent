package cn.ecom.pilot;

import org.apache.commons.csv.*;
import org.apache.poi.ss.usermodel.*;
import org.apache.poi.ss.util.NumberToTextConverter;
import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import java.io.*;
import java.time.ZoneOffset;
import java.util.*;
import java.util.zip.ZipInputStream;
import static cn.ecom.pilot.Store.bad;

/** Normalize workbook cells into the same validated rows as CSV, preserving the uploaded original. */
final class WorkbookInput {
    static String csv(byte[] bytes) throws IOException {
        return csv(bytes,500);
    }
    static String csv(byte[] bytes,int maxRows) throws IOException {
        checkArchive(bytes);
        try (var book=new XSSFWorkbook(new ByteArrayInputStream(bytes))) {
            if (book.getNumberOfSheets()!=1) throw bad("请将需要导入的数据保存在单个工作表中");
            var sheet=book.getSheetAt(0);
            if (sheet.getLastRowNum()>maxRows || sheet.getRow(0)==null) throw bad("工作表需要表头，且最多包含 "+maxRows+" 行数据");
            int width=sheet.getRow(0).getLastCellNum();
            if (width<1 || width>35) throw bad("工作表列数无效");
            var text=new StringWriter();
            try (var out=new CSVPrinter(text,CSVFormat.RFC4180)) {
                for (Row row:sheet) {
                    if (row.getLastCellNum()>width) throw bad("工作表存在超出表头的单元格");
                    var cells=new ArrayList<String>(width);
                    for (int c=0;c<width;c++) cells.add(value(row.getCell(c),value(sheet.getRow(0).getCell(c),"")));
                    if (cells.stream().allMatch(String::isBlank)) throw bad("请移除工作表中间的空行，以保留来源行号");
                    if (row.getRowNum()>0 && sheet.getRow(row.getRowNum()-1)==null) throw bad("请移除工作表中间的空行");
                    out.printRecord(cells);
                }
            }
            return text.toString();
        } catch (org.springframework.web.server.ResponseStatusException e) { throw e; }
        catch (RuntimeException e) { throw bad("无法读取 XLSX，请提供未加密的标准工作簿"); }
    }
    private static String value(Cell cell,String key) {
        if (cell==null) return "";
        return switch (cell.getCellType()) {
            case BLANK -> "";
            case STRING -> cell.getStringCellValue().strip();
            case NUMERIC -> {
                if (!DateUtil.isCellDateFormatted(cell)) yield NumberToTextConverter.toText(cell.getNumericCellValue());
                var when=cell.getLocalDateTimeCellValue();
                yield key.equals("revision_at")?when.toInstant(ZoneOffset.UTC).toString():when.toLocalDate().toString();
            }
            default -> throw bad("工作表含公式、错误值或不支持的单元格，请先转换为文本、日期或数值");
        };
    }
    private static void checkArchive(byte[] bytes) throws IOException {
        try (var zip=new ZipInputStream(new ByteArrayInputStream(bytes))) {
            var buffer=new byte[8192];
            int entries=0,total=0;
            while (zip.getNextEntry()!=null) {
                if (++entries>150) throw bad("工作簿包含过多对象");
                int read;
                while ((read=zip.read(buffer))!=-1) {
                    total+=read;
                    if (total>8*1024*1024) throw bad("工作簿展开后超过 8 MB");
                }
            }
        }
    }
}
