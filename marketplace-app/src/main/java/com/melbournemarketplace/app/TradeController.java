package com.melbournemarketplace.app;

import com.fasterxml.jackson.databind.JsonNode;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RestController;

@RestController
class TradeController {
    static final String PATH = "/api/v1/trades";
    private final ReservationConfirmation confirmation;

    TradeController(ReservationConfirmation confirmation) {
        this.confirmation = confirmation;
    }

    @PostMapping(PATH + "/{id}/confirm-reservation")
    ReservationReceipts.Result confirm(@AuthenticationPrincipal Jwt access, @PathVariable String id,
                                       @RequestBody JsonNode body, HttpServletRequest request,
                                       HttpServletResponse response) {
        if (!request.getParameterMap().isEmpty()) throw DraftRequest.malformed();
        return confirmation.confirm(UUID.fromString(access.getSubject()), DraftRequest.uuid(id),
                CommandHttp.requestKey(request), ConfirmationRequest.parse(body),
                response.getHeader(CorrelationIdFilter.HEADER));
    }
}
