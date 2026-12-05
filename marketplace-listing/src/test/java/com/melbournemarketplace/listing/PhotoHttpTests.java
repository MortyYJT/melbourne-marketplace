package com.melbournemarketplace.listing;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.when;

import com.melbournemarketplace.common.Ids;
import java.io.ByteArrayOutputStream;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Instant;
import java.util.Map;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.security.oauth2.jwt.JwtDecoder;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.springframework.test.context.bean.override.mockito.MockitoBean;

/** Real Tomcat multipart parsing: MockMvc bypasses the container's size limits. */
@SpringBootTest(webEnvironment = SpringBootTest.WebEnvironment.RANDOM_PORT)
class PhotoHttpTests extends ListingInfrastructureTest {
    @Value("${local.server.port}") int port;
    @MockitoBean JwtDecoder decoder;

    @DynamicPropertySource
    static void photos(DynamicPropertyRegistry properties) {
        properties.add("marketplace.photos.dir", () -> PhotoTestSupport.DIR.toString());
    }

    HttpResponse<String> post(byte[] image, byte[] thumb) throws Exception {
        when(decoder.decode(anyString())).thenReturn(Jwt.withTokenValue("t").header("alg", "none")
                .subject(Ids.newId().toString()).issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build());
        String boundary = "----photo" + UUID.randomUUID();
        var body = new ByteArrayOutputStream();
        for (var part : Map.of("image", image, "thumb", thumb).entrySet()) {
            body.writeBytes(("--" + boundary + "\r\nContent-Disposition: form-data; name=\"" + part.getKey()
                    + "\"; filename=\"" + part.getKey() + ".jpg\"\r\nContent-Type: image/jpeg\r\n\r\n").getBytes());
            body.writeBytes(part.getValue());
            body.writeBytes("\r\n".getBytes());
        }
        body.writeBytes(("--" + boundary + "--\r\n").getBytes());
        var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/photos"))
                .header("Authorization", "Bearer t").header("Idempotency-Key", UUID.randomUUID().toString())
                .header("Content-Type", "multipart/form-data; boundary=" + boundary)
                .POST(HttpRequest.BodyPublishers.ofByteArray(body.toByteArray())).build();
        return HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
    }

    @Test
    void aRealMultipartUploadIsStored() throws Exception {
        var response = post(JpegFixtures.jpeg(320, 240), JpegFixtures.jpeg(80, 60));
        assertThat(response.statusCode()).isEqualTo(201);
        assertThat(response.body()).contains("\"ref\":\"p/");
    }

    @Test
    void containerLimitsTurnOversizedRequestsIntoProblemJson413() throws Exception {
        var response = post(new byte[700 * 1024], JpegFixtures.jpeg(80, 60));
        assertThat(response.statusCode()).isEqualTo(413);
        assertThat(response.body()).contains("PAYLOAD_TOO_LARGE");
        assertThat(response.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");
    }

    @Test
    void aMalformedMultipartBodyIsABadRequestNotAServerError() throws Exception {
        when(decoder.decode(anyString())).thenReturn(Jwt.withTokenValue("t").header("alg", "none")
                .subject(Ids.newId().toString()).issuedAt(Instant.now()).expiresAt(Instant.now().plusSeconds(60)).build());
        for (String body : new String[] {"this is not multipart at all", "--other\r\nContent-Disposition: form-data; name=\"image\"\r\n\r\ndata", ""}) {
            var request = HttpRequest.newBuilder(URI.create("http://localhost:" + port + "/api/v1/photos"))
                    .header("Authorization", "Bearer t").header("Idempotency-Key", UUID.randomUUID().toString())
                    .header("Content-Type", "multipart/form-data; boundary=declared-but-absent")
                    .POST(HttpRequest.BodyPublishers.ofString(body)).build();
            var response = HttpClient.newHttpClient().send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).as(body).isEqualTo(400);
            assertThat(response.body()).contains("VALIDATION_FAILED");
            assertThat(response.headers().firstValue("Content-Type").orElse("")).contains("application/problem+json");
        }
    }
}
