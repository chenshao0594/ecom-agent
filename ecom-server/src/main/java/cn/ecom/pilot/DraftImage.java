package cn.ecom.pilot;

import java.io.*;
import java.util.*;
import javax.imageio.ImageIO;
import javax.imageio.stream.MemoryCacheImageInputStream;
import static cn.ecom.pilot.Store.bad;

record DraftImage(String data,String type) {
    static DraftImage check(String data) {
        if (data==null || data.length()>700000) throw bad("请上传不超过 512 KiB 的 PNG 或 JPEG 主图");
        try {
            byte[] bytes=Base64.getDecoder().decode(data);
            if (bytes.length>524288) throw bad("图片超出大小限制");
            try (var input=new MemoryCacheImageInputStream(new ByteArrayInputStream(bytes))) {
                var it=ImageIO.getImageReaders(input);
                if (!it.hasNext()) throw bad("图片无法识别");
                var reader=it.next();
                try {
                    String type=reader.getFormatName().toLowerCase(Locale.ROOT);
                    if (!Set.of("png","jpeg").contains(type)) throw bad("仅支持 PNG 和 JPEG");
                    reader.setInput(input,true,true);
                    int w=reader.getWidth(0),h=reader.getHeight(0);
                    if (w<300 || h<300 || w>4000 || h>4000 || (long)w*h>8000000)
                        throw bad("图片宽高须为 300 至 4000 像素，面积不超过 800 万像素");
                    var pixels=reader.read(0);
                    var out=new ByteArrayOutputStream();
                    if (!ImageIO.write(pixels,type,out) || out.size()>524288) throw bad("图片去除元数据后超限，请压缩后提交");
                    return new DraftImage(Base64.getEncoder().encodeToString(out.toByteArray()),type);
                } finally { reader.dispose(); }
            }
        } catch (IOException | IllegalArgumentException e) { throw bad("图片格式异常"); }
    }
    static List<DraftImage> gallery(List<String> files,DraftImage primary,int existing) {
        if (files==null || files.isEmpty()) return List.of();
        if (files.size()+existing>8) throw bad("平台附图与本机附图合计最多 8 张");
        var result=new ArrayList<DraftImage>();
        var seen=new HashSet<String>();
        if (primary!=null) seen.add(primary.data);
        for (String file:files) {
            var image=check(file);
            if (!seen.add(image.data)) throw bad("主图和附图不可重复");
            result.add(image);
        }
        return result;
    }
    HttpPart multipart(String boundary) {
        byte[] bytes=Base64.getDecoder().decode(data);
        String prefix="--"+boundary+"\r\nContent-Disposition: form-data; name=\"use_case\"\r\n\r\nMAIN_IMAGE\r\n--"+boundary+
                "\r\nContent-Disposition: form-data; name=\"data\"; filename=\"main."+type+"\"\r\nContent-Type: image/"+type+"\r\n\r\n";
        return new HttpPart(prefix,bytes,"\r\n--"+boundary+"--\r\n");
    }
    record HttpPart(String prefix,byte[] file,String suffix) {}
}
