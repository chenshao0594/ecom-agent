package cn.ecom.pilot;

import com.fasterxml.jackson.databind.JsonNode;
import software.amazon.awssdk.http.ContentStreamProvider;
import software.amazon.awssdk.http.SdkHttpMethod;
import software.amazon.awssdk.http.SdkHttpRequest;
import software.amazon.awssdk.http.auth.aws.signer.AwsV4HttpSigner;
import software.amazon.awssdk.identity.spi.AwsCredentialsIdentity;
import software.amazon.awssdk.identity.spi.AwsSessionCredentialsIdentity;

import java.net.URI;
import java.net.http.HttpRequest;
import java.time.Duration;

/** Only deployment-supplied bucket roots, conditional PUT and GET. No bucket enumeration or deletes. */
final class S3Archive {
    private final String region;
    private final AwsCredentialsIdentity credentials;
    S3Archive(JsonNode config) {
        region=config.path("region").asText("");
        var id=config.path("accessKey").asText("");
        var secret=config.path("secretKey").asText("");
        var session=config.path("sessionToken").asText("");
        if (!region.matches("[a-z0-9-]{1,64}") || !id.matches("[a-zA-Z0-9_-]{3,128}")
                || !secret.matches("[!-~]{8,512}") || !session.matches("[!-~]{0,8192}")) throw new IllegalArgumentException();
        credentials=session.isEmpty()?AwsCredentialsIdentity.create(id,secret):AwsSessionCredentialsIdentity.create(id,secret,session);
    }

    HttpRequest request(String url,byte[] bytes) {
        var put=bytes!=null;
        var http=SdkHttpRequest.builder().uri(url).method(put?SdkHttpMethod.PUT:SdkHttpMethod.GET);
        if (put) http.putHeader("If-None-Match","*").putHeader("Content-Type","application/octet-stream");
        var signed=AwsV4HttpSigner.create().sign(req->{
            req.request(http.build()).identity(credentials)
                    .putProperty(AwsV4HttpSigner.SERVICE_SIGNING_NAME,"s3")
                    .putProperty(AwsV4HttpSigner.REGION_NAME,region)
                    .putProperty(AwsV4HttpSigner.DOUBLE_URL_ENCODE,false)
                    .putProperty(AwsV4HttpSigner.NORMALIZE_PATH,false)
                    .putProperty(AwsV4HttpSigner.PAYLOAD_SIGNING_ENABLED,true)
                    .putProperty(AwsV4HttpSigner.CHUNK_ENCODING_ENABLED,false);
            if (put) req.payload(ContentStreamProvider.fromByteArray(bytes));
        });
        var request=HttpRequest.newBuilder(URI.create(url)).timeout(Duration.ofSeconds(10));
        signed.request().headers().forEach((name,values)->{
            if (!name.equalsIgnoreCase("Host") && !name.equalsIgnoreCase("Content-Length"))
                values.forEach(v->request.header(name,v));
        });
        return put?request.PUT(HttpRequest.BodyPublishers.ofByteArray(bytes)).build():request.GET().build();
    }
}
