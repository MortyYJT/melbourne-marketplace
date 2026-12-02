package com.melbournemarketplace.trade;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.common.BusinessException;
import com.melbournemarketplace.common.ErrorCode;
import jakarta.servlet.http.HttpServletResponse;
import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/trades")
class TradeController {
    private final TradeService trades;
    private final ObjectMapper json;
    TradeController(TradeService trades,ObjectMapper json) {this.trades=trades;this.json=json;}
    @ModelAttribute void noStore(HttpServletResponse response) {response.setHeader("Cache-Control","no-store");}
    @GetMapping("/{id}")
    TradeView get(@PathVariable UUID id,@AuthenticationPrincipal Jwt jwt) throws JsonProcessingException {
        return trades.get(id,UUID.fromString(jwt.getSubject()));
    }
    @GetMapping("/mine")
    TradeService.Page mine(@AuthenticationPrincipal Jwt jwt,@Valid @ModelAttribute TradeQuery query) throws JsonProcessingException {
        return trades.mine(UUID.fromString(jwt.getSubject()),query);
    }
    @PostMapping("/{id}/payment-simulation")
    Object pay(@PathVariable UUID id,@AuthenticationPrincipal Jwt jwt,@RequestHeader("Idempotency-Key") UUID key,
               @RequestBody OfferController.EmptyCommand body) throws JsonProcessingException {
        return command(id,jwt,key,TradeExecution.Operation.PAY);
    }
    @PostMapping("/{id}/confirm-handover")
    Object confirm(@PathVariable UUID id,@AuthenticationPrincipal Jwt jwt,@RequestHeader("Idempotency-Key") UUID key,
                   @RequestBody OfferController.EmptyCommand body) throws JsonProcessingException {
        return command(id,jwt,key,TradeExecution.Operation.CONFIRM);
    }
    @PostMapping("/{id}/cancel")
    Object cancel(@PathVariable UUID id,@AuthenticationPrincipal Jwt jwt,@RequestHeader("Idempotency-Key") UUID key,
                  @RequestBody OfferController.EmptyCommand body) throws JsonProcessingException {
        return command(id,jwt,key,TradeExecution.Operation.CANCEL);
    }
    private Object command(UUID id,Jwt jwt,UUID key,TradeExecution.Operation operation) throws JsonProcessingException {
        var result=trades.execute(id,UUID.fromString(jwt.getSubject()),key,operation);
        var body=json.readTree(result.body());
        if (result.status()>=400) throw new BusinessException(ErrorCode.valueOf(body.get("code").asText()),body.get("detail").asText());
        return body;
    }
}
