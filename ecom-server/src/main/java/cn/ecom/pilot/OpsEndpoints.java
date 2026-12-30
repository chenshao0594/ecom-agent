package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Component;
import java.io.*;
import java.net.URI;
import java.net.http.*;
import java.nio.file.*;
import java.time.Duration;
import java.util.*;
import static cn.ecom.pilot.Store.*;

/** Destinations come from operator-only deployment files. Never accept an endpoint from a workspace. */
@Component
class OpsEndpoints {
    @Value("${OPS_LOCAL_DEMO:false}") private boolean local;
    private final Path directory;
    private final Store s;
    private final boolean demo;
    private final String secret;
    private final HttpClient client=HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(3))
            .followRedirects(HttpClient.Redirect.NEVER).build();
    OpsEndpoints(Store s,@Value("${OPS_CONFIG_DIR:.local/operations}") String directory,
                 @Value("${ecom.demo-password:}") String sample,@Value("${OPS_DEMO_SECRET:}") String secret) {
        this.directory=Path.of(directory);this.s=s;this.demo=!sample.isBlank();this.secret=secret;
    }
    boolean demo() {return demo;}
    boolean enabled(String service) {
        return demo?!secret.isBlank():Files.isRegularFile(directory.resolve(service+".json"),LinkOption.NOFOLLOW_LINKS);
    }
    // Never stringify addresses containing SAS parameters or tokens.
    static final class Destination {
        private final String base,query,bearer;
        private S3Archive s3;
        Destination(String base,String query,String bearer) { this.base=base;this.query=query;this.bearer=bearer; }
        String identity() {return TikTokShop.digest(s3==null?base:"s3:"+base);}
        HttpRequest object(String key,byte[] data) {
            if (s3!=null) return s3.request(base+"/"+key,data);
            var builder=request("/"+key).header("x-ms-version","2023-11-03");
            if (data==null) return builder.GET().build();
            return builder.header("If-None-Match","*").header("x-ms-blob-type","BlockBlob")
                    .header("Content-Type","application/octet-stream").PUT(HttpRequest.BodyPublishers.ofByteArray(data)).build();
        }
        HttpRequest.Builder request(String suffix) {
            var req=HttpRequest.newBuilder(URI.create(base+suffix+query)).timeout(Duration.ofSeconds(10));
            if (!bearer.isEmpty()) req.header("Authorization","Bearer "+bearer);
            return req;
        }
    }
    Destination destination(String service) {
        if (!enabled(service)) throw conflict("当前环境未启用此服务");
        boolean blob=service.equals("archive");
        if (demo) return new Destination((local?"http://127.0.0.1:18091/":"http://ops-demo:8091/")+(blob?"originals":"alerts"),"",secret);
        try {
            JsonNode json=s.json.readTree(Files.readString(directory.resolve(service+".json")));
            var uri=URI.create(json.path("url").asText());
            if (!"https".equals(uri.getScheme()) || uri.getHost()==null || uri.getUserInfo()!=null
                    || uri.getFragment()!=null || !uri.normalize().equals(uri) || uri.getPort()!=-1 && uri.getPort()!=443)
                throw new IllegalArgumentException();
            if (blob && "s3".equals(json.path("provider").asText())) {
                if (uri.getRawQuery()!=null || uri.getPort()!=-1 || !uri.getRawPath().matches("(/[a-zA-Z0-9_-][a-zA-Z0-9_.-]*)*"))
                    throw new IllegalArgumentException();
                var dest=new Destination(uri.toASCIIString(),"","");
                dest.s3=new S3Archive(json);
                return dest;
            }
            if (blob) {
                if (!uri.getHost().matches("[a-z0-9]{3,24}[.]blob[.]core[.]windows[.]net")
                        || !uri.getRawPath().matches("/[a-z0-9-]{3,63}") || uri.getRawQuery()==null
                        || !uri.getRawQuery().matches("(^|.*&)sig=[^&]+(&.*)?")) throw new IllegalArgumentException();
                return new Destination("https://"+uri.getRawAuthority()+uri.getRawPath(),"?"+uri.getRawQuery(),"");
            }
            var token=json.path("token").asText("");
            if (!token.matches("[!-~]{16,1024}") || uri.getQuery()!=null) throw new IllegalArgumentException();
            return new Destination(uri.toASCIIString(),"",token);
        } catch (IOException | RuntimeException e) { throw conflict("服务配置无效，请平台管理员核对私有配置"); }
    }
    HttpResponse<InputStream> send(HttpRequest request) throws IOException,InterruptedException {
        return client.send(request,HttpResponse.BodyHandlers.ofInputStream());
    }
    byte[] original(Destination target,String key,byte[] upload) {
        try {
            if (upload!=null) {
                var response=send(target.object(key,upload));
                try (var body=response.body()) {
                    if (response.statusCode()!=(target.s3==null?201:200) && response.statusCode()!=412) throw new IOException();
                }
            }
            var reply=send(target.object(key,null));
            try (var body=reply.body()) {
                if (reply.statusCode()!=200) throw new IOException();
                // ofInputStream returns on headers. Bound the body read even if the peer stalls.
                var timeout=java.util.concurrent.CompletableFuture.runAsync(()->{
                    try {body.close();} catch (IOException ignored) {}
                },java.util.concurrent.CompletableFuture.delayedExecutor(10,java.util.concurrent.TimeUnit.SECONDS));
                byte[] data;
                try {data=body.readNBytes(MaterialArchive.MAX_BYTES+1);}
                finally {timeout.cancel(false);}
                if (data.length==0 || data.length>MaterialArchive.MAX_BYTES) throw new IOException();
                return data;
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw conflict("读取原件中断，请稍后重试");
        } catch (IOException | IllegalArgumentException e) {
            throw conflict("对象存储读写失败，请核对服务配置后重试");
        }
    }
}
