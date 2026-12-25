package com.melbournemarketplace.trade;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.Ids;
import com.nimbusds.jose.*;
import com.nimbusds.jose.crypto.RSASSASigner;
import com.nimbusds.jose.jwk.*;
import com.sun.net.httpserver.HttpServer;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.*;
import java.nio.file.Path;
import java.security.KeyPairGenerator;
import java.security.interfaces.RSAPublicKey;
import java.security.interfaces.RSAPrivateKey;
import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.test.web.server.LocalServerPort;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.web.servlet.MockMvc;
import org.testcontainers.containers.*;

import static org.assertj.core.api.Assertions.assertThat;
import static org.springframework.security.test.web.servlet.request.SecurityMockMvcRequestPostProcessors.jwt;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

// Run after packaging Listing: -pl marketplace-listing,marketplace-trade -am verify.
@SpringBootTest(webEnvironment=SpringBootTest.WebEnvironment.RANDOM_PORT,
        properties="marketplace.internal-token=listing-race-test-only")
@AutoConfigureMockMvc
class OfferListingRaceIT extends TradeInfrastructureTest {
    @LocalServerPort int tradePort;
    @Autowired MockMvc mvc;
    @Autowired ObjectMapper json;
    @Autowired JdbcTemplate jdbc;
    final HttpClient http=HttpClient.newHttpClient();
    HttpResponse<String> listing(int port,String path,String token,String body) throws Exception {
        return http.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:"+port+path)).timeout(Duration.ofSeconds(5))
                .header("Authorization","Bearer "+token).header("Idempotency-Key",UUID.randomUUID().toString())
                .header("Content-Type","application/json").POST(HttpRequest.BodyPublishers.ofString(body)).build(),HttpResponse.BodyHandlers.ofString());
    }
    @Test void acceptRacesRealListingUnpublishThroughTheInternalHttpApi() throws Exception {
        Path listingJar=Path.of("../marketplace-listing/target/marketplace-listing-"+System.getProperty("listing.version")+".jar");
        assertThat(listingJar).as("Packaged Listing fixture is missing; run verify with -am to build it: %s",listingJar).isRegularFile();
        var generator=KeyPairGenerator.getInstance("RSA");generator.initialize(2048);var keys=generator.generateKeyPair();
        byte[] jwks=new JWKSet(new RSAKey.Builder((RSAPublicKey)keys.getPublic()).keyID("race-test").build()).toString().getBytes(java.nio.charset.StandardCharsets.UTF_8);
        var server=HttpServer.create(new InetSocketAddress("127.0.0.1",0),0);
        server.createContext("/jwks",exchange->{exchange.getResponseHeaders().set("Content-Type","application/json");
            exchange.sendResponseHeaders(200,jwks.length);exchange.getResponseBody().write(jwks);exchange.close();});server.start();
        try(var pg=new PostgreSQLContainer<>("postgres:17");var redis=new GenericContainer<>("redis:7.4").withExposedPorts(6379)) {
            pg.start();redis.start();
            var process=new ProcessBuilder(Path.of(System.getProperty("java.home"),"bin","java").toString(),"-Xmx128m",
                    "-XX:MaxDirectMemorySize=32m","-jar",listingJar.toString(),
                    "--server.port=0","--spring.datasource.url="+pg.getJdbcUrl(),"--spring.datasource.username="+pg.getUsername(),
                    "--spring.datasource.password="+pg.getPassword(),"--marketplace.redis.address=redis://"+redis.getHost()+":"+redis.getMappedPort(6379),
                    "--marketplace.services.trade-url=http://127.0.0.1:"+tradePort,"--marketplace.internal-token=listing-race-test-only",
                    "--marketplace.auth.jwk-set-uri=http://127.0.0.1:"+server.getAddress().getPort()+"/jwks")
                    .redirectErrorStream(true).start();
            try {
                // Capture the random HTTP port from Spring's startup event, with a bounded future.
                var port=new CompletableFuture<Integer>();
                var log=Path.of("target/listing-race.log");
                Thread reader=Thread.startVirtualThread(()->{
                    try(var lines=process.inputReader();var output=java.nio.file.Files.newBufferedWriter(log)) {
                        String line;
                        var pattern=java.util.regex.Pattern.compile("Tomcat started on port ([0-9]+)");
                        while((line=lines.readLine())!=null) { output.write(line);output.newLine();output.flush();
                            var match=pattern.matcher(line);if(match.find())port.complete(Integer.parseInt(match.group(1))); }
                    } catch(Exception error) {port.completeExceptionally(error);}
                });
                int listingPort=port.get(45,TimeUnit.SECONDS);
                UUID seller=Ids.newId();
                Map<String,Object> claims=Map.of("sub",seller.toString(),"jti",UUID.randomUUID().toString(),"iat",Instant.now().minusSeconds(5).getEpochSecond(),"exp",Instant.now().plusSeconds(600).getEpochSecond());
                var signed=new JWSObject(new JWSHeader.Builder(JWSAlgorithm.RS256).keyID("race-test").build(),new Payload(claims));
                signed.sign(new RSASSASigner((RSAPrivateKey)keys.getPrivate()));String token=signed.serialize();
                for(int i=0;i<2;i++) {
                    var created=listing(listingPort,"/api/v1/listings",token,"{\"title\":\"Desk\",\"description\":\"Used desk\",\"category\":\"furniture\",\"condition\":\"GOOD\",\"priceCents\":1200,\"imageRefs\":[\"demo/desk.jpg\"],\"suburb\":\"Carlton\"}");
                    assertThat(created.statusCode()).isEqualTo(201);
                    UUID id=UUID.fromString(json.readTree(created.body()).get("id").asText());
                    assertThat(listing(listingPort,"/api/v1/listings/"+id+"/publish",token,"{\"expectedContentVersion\":1}").statusCode()).isEqualTo(200);
                    UUID buyer=Ids.newId();
                    String offer=mvc.perform(post("/api/v1/listings/"+id+"/offers").with(jwt().jwt(j->j.subject(buyer.toString())))
                            .header("Idempotency-Key",UUID.randomUUID()).contentType("application/json").content("{\"amountCents\":1200}"))
                            .andExpect(status().isCreated()).andReturn().getResponse().getContentAsString();
                    String offerId=json.readTree(offer).get("id").asText();
                    boolean acceptFirst=i==0;
                    var results=OrderedRace.run(jdbc,id,acceptFirst,Duration.ofMillis(750),
                            ()->mvc.perform(post("/api/v1/offers/"+offerId+"/accept")
                                .with(jwt().jwt(j->j.subject(seller.toString()))).header("Idempotency-Key",UUID.randomUUID())
                                .contentType("application/json").content("{}")).andReturn().getResponse(),
                            ()->listing(listingPort,"/api/v1/listings/"+id+"/unpublish",token,"{\"expectedContentVersion\":1}"));
                    var a=(org.springframework.mock.web.MockHttpServletResponse)results.get(0);
                    var u=(HttpResponse<?>)results.get(1);
                    assertThat(a.getStatus()).isEqualTo(acceptFirst?201:409);
                    assertThat(u.statusCode()).isEqualTo(acceptFirst?409:200);
                    if(acceptFirst) {
                        assertThat(json.readTree(u.body().toString()).get("code").asText()).isEqualTo("VERSION_CONFLICT");
                        TradeInvariants.check(jdbc,json,id,2,"TradeReserved");
                    } else {
                        assertThat(json.readTree(a.getContentAsString()).get("code").asText()).isEqualTo("LISTING_LOCKED");
                        TradeInvariants.check(jdbc,json,id,2);
                    }
                }
                process.destroy();reader.join(5000);
            } finally {process.destroy();if(!process.waitFor(5,TimeUnit.SECONDS))process.destroyForcibly();}
        } finally {server.stop(0);}
    }
}
