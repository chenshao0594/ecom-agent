package cn.ecom.pilot;

import org.apache.poi.xssf.usermodel.XSSFWorkbook;
import org.springframework.http.*;
import java.io.*;
import java.util.*;

final class IamWorkbook {
    static ResponseEntity<byte[]> export(String name,List<String> columns,List<Map<String,Object>> data) {
        try (var book=new XSSFWorkbook(); var out=new ByteArrayOutputStream()) {
            var sheet=book.createSheet(name);
            var head=sheet.createRow(0);
            for (int i=0;i<columns.size();i++) {
                head.createCell(i).setCellValue(columns.get(i));
                sheet.setColumnWidth(i,5200);
            }
            for (var record:data) {
                var row=sheet.createRow(sheet.getLastRowNum()+1);
                for (int i=0;i<columns.size();i++)
                    row.createCell(i).setCellValue(Objects.toString(record.get(columns.get(i)),""));
            }
            book.write(out);
            return ResponseEntity.ok().contentType(MediaType.parseMediaType("application/vnd.openxmlformats-officedocument.spreadsheetml.sheet"))
                    .cacheControl(CacheControl.noStore()).header(HttpHeaders.CONTENT_DISPOSITION,"attachment; filename="+name+".xlsx")
                    .body(out.toByteArray());
        } catch (IOException e) { throw Store.conflict("生成工作簿失败"); }
    }
}
