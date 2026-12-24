package com.melbournemarketplace.user;

import jakarta.validation.Valid;
import java.util.UUID;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;

@RestController
@RequestMapping("/api/v1/users")
class UserController {
    private final UserProfiles profiles;

    UserController(UserProfiles profiles) { this.profiles = profiles; }

    @GetMapping("/me")
    UserProfiles.PrivateProfile me(@AuthenticationPrincipal Jwt jwt) {
        return profiles.privateProfile(UUID.fromString(jwt.getSubject()));
    }

    @PatchMapping("/me")
    UserProfiles.PrivateProfile patch(@AuthenticationPrincipal Jwt jwt, @Valid @RequestBody ProfilePatch patch) {
        return profiles.patch(UUID.fromString(jwt.getSubject()), patch);
    }

    @GetMapping("/{id}")
    UserProfiles.PublicProfile publicProfile(@PathVariable UUID id) {
        return profiles.publicProfile(id);
    }
}
