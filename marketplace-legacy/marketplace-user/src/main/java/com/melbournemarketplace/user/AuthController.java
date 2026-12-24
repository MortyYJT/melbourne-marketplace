package com.melbournemarketplace.user;

import jakarta.validation.Valid;
import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import org.springframework.http.CacheControl;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/auth")
class AuthController {
    record RegisterRequest(@NotBlank @Email String email, @ValidPassword String password,
                           @NotBlank String displayName) {}
    record LoginRequest(@NotBlank @Email String email, @ValidPassword String password) {}
    record RefreshRequest(@NotBlank String refreshToken) {}
    private final AuthenticationService authentication;

    AuthController(AuthenticationService authentication) { this.authentication = authentication; }

    @PostMapping("/register")
    @ResponseStatus(HttpStatus.CREATED)
    UserProfiles.PrivateProfile register(@Valid @RequestBody RegisterRequest request) {
        return authentication.register(request.email(), request.password(), request.displayName());
    }

    @PostMapping("/login")
    ResponseEntity<TokenIssuer.TokenPair> login(@Valid @RequestBody LoginRequest request) {
        return tokens(authentication.login(request.email(), request.password()));
    }

    @PostMapping("/refresh")
    ResponseEntity<TokenIssuer.TokenPair> refresh(@Valid @RequestBody RefreshRequest request) {
        return tokens(authentication.rotate(request.refreshToken()));
    }

    @PostMapping("/logout")
    @ResponseStatus(HttpStatus.NO_CONTENT)
    void logout(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody RefreshRequest request) {
        authentication.logout(jwt, request.refreshToken());
    }

    private ResponseEntity<TokenIssuer.TokenPair> tokens(TokenIssuer.TokenPair pair) {
        return ResponseEntity.ok().cacheControl(CacheControl.noStore()).body(pair);
    }
}
