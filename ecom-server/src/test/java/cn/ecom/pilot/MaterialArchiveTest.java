package cn.ecom.pilot;

import java.io.*;
import java.net.http.*;
import java.nio.file.*;
import java.util.*;
import org.junit.jupiter.api.*;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.test.context.ActiveProfiles;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.Mockito.*;

@SpringBootTest
@ActiveProfiles("test")
class MaterialArchiveTest {
    @Autowired Store s;
    @Autowired Materials materials;
    @TempDir Path directory;
    final String tenant=Store.id();
    final byte[] original="business_date,sku,market,available_units,avg_daily_units,replenishment_days\n2026-01-01,A,US,3,1,5".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    String id;
    private final List<HttpRequest> calls=new ArrayList<>();
    private byte[] reply=original;
    private boolean revoke;
    private MaterialArchive service;
    @BeforeEach void init() throws Exception {
        s.db.update("insert into workspace(id,name) values(?,?)",tenant,tenant);
        TestIdentity.authenticate(TestIdentity.create(s,tenant,tenant,"ADMIN"));
        s.db.update("insert into membership(tenant,login,role) values (?,?,'ADMIN')",tenant,tenant);
        s.db.update("insert into shop(tenant,id,name,market,source_key) values (?,'us','store','US','')",tenant);
        id=(String)s.scoped(tenant,()->materials.ingest(tenant,"us","OBSERVATION","sample.csv",original,tenant)).get("id");
        Files.writeString(directory.resolve("archive.json"),s.encode(Map.of("url","https://acme.blob.core.windows.net/files?sp=rc&sig=fixture")));
        var gateway=new OpsEndpoints(s,directory.toString(),"","") {
            @Override HttpResponse<InputStream> send(HttpRequest req) {
                calls.add(req);
                @SuppressWarnings("unchecked") HttpResponse<InputStream> response=mock(HttpResponse.class);
                boolean put=req.method().equals("PUT");
                when(response.statusCode()).thenReturn(put && req.headers().firstValue("x-ms-version").isPresent()?412:200);
                when(response.body()).thenReturn(new ByteArrayInputStream(put?new byte[0]:reply));
                if (revoke) s.db.update("update membership set active=false where tenant=?",tenant);
                return response;
            }
        };
        service=new MaterialArchive(s,gateway);
    }
    @AfterEach void close(){SecurityContextHolder.clearContext();}

    @Test void conditionalPutAlwaysReadsBackAndPreservesTheDownloadAfterMigration() {
        service.handle(tenant,tenant,id,"archive",0);
        assertThat(calls).extracting(HttpRequest::method).containsExactly("PUT","GET");
        assertThat(calls.getFirst().uri().getPath()).matches("/files/[0-9a-f]{64}");
        assertThat(calls.getFirst().headers().firstValue("If-None-Match")).contains("*");
        assertThat(calls.getFirst().headers().firstValue("x-ms-blob-type")).contains("BlockBlob");
        assertThat(s.one("select raw_file from material where tenant=? and id=?",tenant,id).get("raw_file")).isNull();
        assertThat(service.handle(tenant,tenant,id,"download",0).content()).isEqualTo(original);
        assertThatThrownBy(()->service.handle(tenant,tenant,id,"restore",0)).hasMessageContaining("版本");
        reply=new byte[]{1};
        assertThatThrownBy(()->service.handle(tenant,tenant,id,"restore",1)).hasMessageContaining("摘要");
        reply=original;
        service.handle(tenant,tenant,id,"verify",1);
        service.handle(tenant,tenant,id,"restore",2);
        calls.clear();
        assertThat(service.handle(tenant,tenant,id,"download",0).content()).isEqualTo(original);
        assertThat(calls).isEmpty();
    }
    @Test void damagedOrUntrustedStorageCannotDiscardOriginal() throws IOException {
        reply=new byte[]{2};
        assertThatThrownBy(()->service.handle(tenant,tenant,id,"archive",0)).hasMessageContaining("摘要");
        Files.writeString(directory.resolve("archive.json"),s.encode(Map.of("url","https://untrusted.example/files?sig=fixture")));
        assertThatThrownBy(()->service.handle(tenant,tenant,id,"archive",0)).hasMessageContaining("配置");
        assertThat(service.handle(tenant,tenant,id,"download",0).content()).isEqualTo(original);
        assertThat(calls).hasSize(2);
    }
    @Test void revokedAccessDuringStorageReadCannotReturnBytes() {
        service.handle(tenant,tenant,id,"archive",0);
        revoke=true;
        assertThatThrownBy(()->service.handle(tenant,tenant,id,"download",0)).hasMessageContaining("权限");
    }

    @Test void s3SignsBothThePayloadAndTheConditionalWriteAndAllowsSessionRotation() throws Exception {
        var config=directory.resolve("archive.json");
        var options=new HashMap<>(Map.of("url","https://test.s3.us-east-1.amazonaws.com/prefix","provider","s3",
                "region","us-east-1","accessKey","demo","secretKey","sampleCredential","sessionToken","temporary"));
        Files.writeString(config,s.encode(options));
        service.handle(tenant,tenant,id,"archive",0);
        assertThat(calls).hasSize(2);
        for (var req:calls) {
            assertThat(req.uri().getPath()).matches("/prefix/[a-f0-9]{64}");
            assertThat(req.headers().firstValue("Authorization").orElseThrow()).contains("AWS4-HMAC-SHA256 Credential=demo/","/us-east-1/s3/aws4_request");
            assertThat(req.headers().firstValue("x-amz-security-token")).contains("temporary");
            var hash=java.security.MessageDigest.getInstance("SHA-256").digest(req.method().equals("PUT")?original:new byte[0]);
            assertThat(req.headers().firstValue("x-amz-content-sha256")).contains(HexFormat.of().formatHex(hash));
        }
        assertThat(calls.getFirst().headers().firstValue("If-None-Match")).contains("*");
        options.put("sessionToken","rotated");
        Files.writeString(config,s.encode(options));
        service.handle(tenant,tenant,id,"restore",1);
        assertThat(calls.getLast().headers().firstValue("x-amz-security-token")).contains("rotated");
    }
}
