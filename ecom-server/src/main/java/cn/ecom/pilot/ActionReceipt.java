package cn.ecom.pilot;

import org.apache.commons.csv.*;
import org.springframework.web.multipart.MultipartFile;
import java.io.*;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.util.*;
import static cn.ecom.pilot.Store.bad;

class ActionReceipt {
    record File(String name,String text,Map<String,String> row) {}
    static File read(MultipartFile file) {
        if (file.isEmpty() || file.getSize()>32768) throw bad("请上传不超过 32 KB 的单行 UTF-8 CSV 回执");
        try {
            String text=StandardCharsets.UTF_8.newDecoder().decode(ByteBuffer.wrap(file.getBytes())).toString();
            String csv=text.startsWith("\uFEFF")?text.substring(1):text;
            try (var parser=CSVFormat.RFC4180.builder().setHeader().setSkipHeaderRecord(true).setTrim(true)
                    .setDuplicateHeaderMode(DuplicateHeaderMode.DISALLOW).build().parse(new StringReader(csv))) {
                var rows=parser.getRecords();
                if (rows.size()!=1 || !rows.getFirst().isConsistent()) throw bad("每份回执须完整对应一项批准的操作");
                var name=Objects.toString(file.getOriginalFilename(),"receipt.csv").replaceAll("[\\p{Cntrl}/\\\\]","_");
                return new File(name.substring(0,Math.min(name.length(),160)),text,rows.getFirst().toMap());
            }
        } catch (IOException | IllegalArgumentException e) { throw bad("回执 CSV 格式无效"); }
    }
    static String print(Map<String,String> fields) {
        try {
            var buffer=new StringWriter();
            try (var printer=new CSVPrinter(buffer,CSVFormat.RFC4180)) {
                printer.printRecord(fields.keySet());
                printer.printRecord(fields.values().stream().map(ActionReceipt::cell).toList());
            }
            return buffer.toString();
        } catch (IOException e) { throw new IllegalStateException(e); }
    }
    static String cell(String value) {
        return !value.isEmpty() && "=+@-\t\r\n".indexOf(value.charAt(0))>=0?"'"+value:value;
    }
}
