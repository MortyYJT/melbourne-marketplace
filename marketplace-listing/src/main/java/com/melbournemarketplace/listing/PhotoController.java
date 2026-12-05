package com.melbournemarketplace.listing;

import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.UUID;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.security.core.annotation.AuthenticationPrincipal;
import org.springframework.security.oauth2.jwt.Jwt;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.multipart.MultipartFile;

@RestController
@RequestMapping("/api/v1/photos")
class PhotoController {
    private final PhotoService photos;
    PhotoController(PhotoService photos) { this.photos = photos; }

    @ModelAttribute
    void noStore(HttpServletResponse response) { response.setHeader("Cache-Control", "no-store"); }

    @PostMapping(consumes = MediaType.MULTIPART_FORM_DATA_VALUE)
    ResponseEntity<PhotoStored> upload(@AuthenticationPrincipal Jwt jwt, @RequestHeader("Idempotency-Key") UUID key,
                                       @RequestPart("image") MultipartFile image,
                                       @RequestPart("thumb") MultipartFile thumb) throws IOException {
        return ResponseEntity.status(201).body(photos.upload(UUID.fromString(jwt.getSubject()), key, image, thumb));
    }
}
