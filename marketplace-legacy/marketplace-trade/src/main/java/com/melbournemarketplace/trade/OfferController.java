package com.melbournemarketplace.trade;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import jakarta.validation.constraints.Max;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
class OfferController {
    record Submit(@NotNull @Min(0) @Max(9007199254740991L) Long amountCents) {}
    record EmptyCommand() {}
    private final OfferService service;
    private final ObjectMapper json;
    OfferController(OfferService service,ObjectMapper json) {this.service=service;this.json=json;}
    @ModelAttribute void noStore(HttpServletResponse response) {response.setHeader("Cache-Control","no-store");}
    @PostMapping("/api/v1/listings/{id}/offers")
    ResponseEntity<?> submit(@PathVariable UUID id,@AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") UUID key,@Valid @RequestBody Submit input) throws JsonProcessingException {
        return command(id,jwt,key,OfferExecution.Operation.SUBMIT,input.amountCents());
    }
    @PostMapping("/api/v1/offers/{id}/accept")
    ResponseEntity<?> accept(@PathVariable UUID id,@AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") UUID key,@RequestBody EmptyCommand input) throws JsonProcessingException {
        return command(id,jwt,key,OfferExecution.Operation.ACCEPT,null);
    }
    @PostMapping("/api/v1/offers/{id}/reject")
    ResponseEntity<?> reject(@PathVariable UUID id,@AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") UUID key,@RequestBody EmptyCommand input) throws JsonProcessingException {
        return command(id,jwt,key,OfferExecution.Operation.REJECT,null);
    }
    @PostMapping("/api/v1/offers/{id}/withdraw")
    ResponseEntity<?> withdraw(@PathVariable UUID id,@AuthenticationPrincipal Jwt jwt,
            @RequestHeader("Idempotency-Key") UUID key,@RequestBody EmptyCommand input) throws JsonProcessingException {
        return command(id,jwt,key,OfferExecution.Operation.WITHDRAW,null);
    }
    @GetMapping("/api/v1/offers/mine")
    OfferService.Page mine(@AuthenticationPrincipal Jwt jwt,@Valid @ModelAttribute OfferQuery query) {
        return service.mine(UUID.fromString(jwt.getSubject()),query);
    }
    private ResponseEntity<?> command(UUID id,Jwt jwt,UUID key,OfferExecution.Operation operation,Long amount) throws JsonProcessingException {
        var result=service.execute(id,UUID.fromString(jwt.getSubject()),key,operation,amount);
        var body=json.readTree(result.body());
        if (result.status()>=400) throw new BusinessException(ErrorCode.valueOf(body.get("code").asText()),body.get("detail").asText());
        var response=ResponseEntity.status(result.status());
        if (result.location()!=null) response.header("Location",result.location());
        return response.body(body);
    }
}
