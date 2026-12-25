package com.melbournemarketplace.app;

import com.melbournemarketplace.user.UserAccounts;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.Part;
import java.io.IOException;
import java.util.HashMap;
import java.util.Map;
import java.util.UUID;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.ResponseStatus;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.server.ResponseStatusException;

@RestController
final class PhotoController {
    static final String PATH = "/api/v1/photos";
    private final UserAccounts accounts;
    private final PhotoUploads uploads;

    PhotoController(UserAccounts accounts, PhotoUploads uploads) {
        this.accounts = accounts;
        this.uploads = uploads;
    }

    @PostMapping(PATH)
    @ResponseStatus(HttpStatus.CREATED)
    PhotoUploads.Result upload(@AuthenticationPrincipal Jwt access, HttpServletRequest request) {
        var owner = UUID.fromString(access.getSubject());
        if (accounts.account(owner).isEmpty()) throw new ResponseStatusException(HttpStatus.UNAUTHORIZED);
        var key = CommandHttp.requestKey(request);
        var parts = parts(request);
        return uploads.upload(owner, key, bytes(parts.get("image")), bytes(parts.get("thumb")));
    }

    private Map<String, Part> parts(HttpServletRequest request) {
        if (request.getContentType() == null || !MediaType.MULTIPART_FORM_DATA.includes(
                MediaType.parseMediaType(request.getContentType()))) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
        try {
            var all = request.getParts();
            var parts = new HashMap<String, Part>();
            for (var part : all) parts.put(part.getName(), part);
            if (all.size() != 2 || !parts.containsKey("image") || !parts.containsKey("thumb")) {
                throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
            }
            return parts;
        } catch (IllegalStateException tooLarge) {
            throw new ResponseStatusException(HttpStatus.UNPROCESSABLE_ENTITY);
        } catch (IOException | ServletException malformed) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }

    private byte[] bytes(Part part) {
        try (var stream = part.getInputStream()) {
            return stream.readAllBytes();
        } catch (IOException unreadable) {
            throw new ResponseStatusException(HttpStatus.BAD_REQUEST);
        }
    }
}
