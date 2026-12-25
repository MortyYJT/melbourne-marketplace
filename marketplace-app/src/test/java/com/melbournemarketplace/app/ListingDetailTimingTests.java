package com.melbournemarketplace.app;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.datatype.jsr310.JavaTimeModule;
import com.melbournemarketplace.listing.CurrentListings;
import com.melbournemarketplace.listing.CurrentListings.Current;
import com.melbournemarketplace.listing.CurrentListings.Media;
import com.melbournemarketplace.listing.Draft;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.trade.ListingAccess;
import com.melbournemarketplace.user.CancellationRisk;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;

class ListingDetailTimingTests {
    private static final Instant DEADLINE = Instant.parse("2026-01-01T12:00:00Z");
    private final UUID listing = UUID.randomUUID();
    private final UUID seller = UUID.randomUUID();
    private final UUID viewer = UUID.randomUUID();
    private final List<UUID> ids = List.of(UUID.randomUUID(), UUID.randomUUID(), UUID.randomUUID());
    private final CurrentListings listings = mock(CurrentListings.class);
    private final DraftListings clock = mock(DraftListings.class);
    private final ListingAccess access = mock(ListingAccess.class);
    private final DraftVersions versions = mock(DraftVersions.class);
    private final PhotoStore photos = mock(PhotoStore.class);
    private final CancellationRisk risk = mock(CancellationRisk.class);
    private final ListingDetails details = new ListingDetails(listings, clock, access, versions, photos,
            new ObjectMapper().registerModule(new JavaTimeModule()), risk);
    private final List<String> signed = new ArrayList<>();
    private Instant now = DEADLINE.minusNanos(1000);
    private boolean expireDuringContent;
    private int expireOnCall;

    @BeforeEach
    void liveListing() {
        when(risk.countAt(any(), any())).thenReturn(new CancellationRisk.Count(0, null));
        when(clock.decisionTime()).thenAnswer(call -> now);
        when(listings.lock(listing)).thenReturn(Optional.of(new Current(seller, "AVAILABLE", 2, 5,
                null, null, DEADLINE.minusSeconds(3600), DEADLINE)));
        when(listings.lockMedia(listing, 2, seller)).thenReturn(List.of(
                new Media(ids.get(0), 1, "first", "cover", now),
                new Media(ids.get(1), 2, "second", null, now),
                new Media(ids.get(2), 3, "third", null, now)));
        when(versions.content(listing, 2)).thenAnswer(call -> {
            if (expireDuringContent) now = DEADLINE;
            return new Draft("Desk", "Oak", null, null, "FIXED", 100L, null, null, null,
                    List.of("PICKUP"), null, null, null, ids);
        });
        when(photos.sign(any(), anyString())).thenAnswer(call -> {
            String variant = call.getArgument(1);
            signed.add(variant);
            if (signed.size() == expireOnCall) now = DEADLINE;
            return new PhotoStore.Image(call.getArgument(0), variant, DEADLINE.plusSeconds(300));
        });
    }

    private void hidden(UUID actor) {
        assertThatThrownBy(() -> details.read(listing, actor))
                .isInstanceOfSatisfying(ResponseStatusException.class,
                        failure -> assertThat(failure.getStatusCode()).isEqualTo(HttpStatus.NOT_FOUND));
    }

    @Test
    void liveReadReturnsTheSameOrderedCoverImagesAndVersions() {
        var body = details.read(listing, null);
        assertThat(signed).containsExactly("cover", "first", "second", "third");
        assertThat(body.at("/cover/photoId").asText()).isEqualTo(ids.getFirst().toString());
        assertThat(body.get("images").valueStream().map(node -> UUID.fromString(node.get("photoId").asText())))
                .containsExactlyElementsOf(ids);
        assertThat(body.get("contentVersion").asLong()).isEqualTo(2);
        assertThat(body.get("readVersion").asLong()).isEqualTo(5);
        assertThat(body.get("title").asText()).isEqualTo("Desk");
    }

    @Test
    void expiryWhileReadingContentPreventsEveryGuestSignature() {
        expireDuringContent = true;
        hidden(null);
        verifyNoInteractions(photos);
    }

    @Test
    void expiryWhileReadingContentAlsoEndsFrozenOfferAccess() {
        var trade = UUID.randomUUID();
        when(listings.lock(listing)).thenReturn(Optional.of(new Current(seller, "RESERVED", 2, 5,
                trade, null, DEADLINE.minusSeconds(3600), null)));
        when(access.lockTrade(listing, 2, seller, viewer, trade)).thenReturn(Optional.of(
                new ListingAccess.Evidence(UUID.randomUUID(), "RESERVED", null, null, DEADLINE)));
        expireDuringContent = true;
        hidden(viewer);
        verifyNoInteractions(photos);
    }

    @Test
    void missingStorageCannotMaskExpiredAccess() {
        when(photos.sign(any(), anyString())).thenThrow(PhotoStore.unavailable());
        expireDuringContent = true;
        hidden(null);
        verifyNoInteractions(photos);
    }

    @ParameterizedTest
    @ValueSource(ints = {1, 2, 3, 4})
    void expiryDuringSigningStopsSubsequentVariantsAndSuppressesTheResponse(int call) {
        expireOnCall = call;
        hidden(null);
        assertThat(signed).containsExactlyElementsOf(List.of("cover", "first", "second", "third").subList(0, call));
    }
}
