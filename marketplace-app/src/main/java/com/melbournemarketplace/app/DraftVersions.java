package com.melbournemarketplace.app;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.melbournemarketplace.app.CommandClaims.Conflict;
import com.melbournemarketplace.app.ListingCommands.Target;
import com.melbournemarketplace.app.ListingCommands.Result;
import com.melbournemarketplace.common.Ids;
import com.melbournemarketplace.common.Outbox;
import com.melbournemarketplace.listing.Draft;
import com.melbournemarketplace.listing.DraftListings;
import com.melbournemarketplace.search.SearchText;
import java.util.List;
import java.util.UUID;
import java.util.stream.Stream;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.dao.DataRetrievalFailureException;
import org.springframework.http.HttpStatus;
import org.springframework.stereotype.Component;
import org.springframework.web.server.ResponseStatusException;

@Component
final class DraftVersions {
    private final DraftListings listings;
    private final Outbox outbox;
    private final ObjectMapper json;
    private final int historyDays;

    DraftVersions(DraftListings listings, Outbox outbox, ObjectMapper json,
                  @Value("${marketplace.photos.history-days:60}") int historyDays) {
        if (historyDays < 1) throw new IllegalArgumentException("Photo history retention must be positive.");
        this.historyDays = historyDays;
        this.listings = listings;
        this.outbox = outbox;
        this.json = json;
    }

    Result create(UUID seller, Draft draft) {
        var id = Ids.newId();
        listings.create(id, seller);
        var categories = lockReferences(seller, draft, List.of());
        append(seller, id, 1, draft, categories);
        return new Result(id);
    }

    Result edit(UUID seller, Target edit, Draft changes) {
        var id = edit.id();
        var state = listings.lockOwned(id, seller).orElseThrow(() -> new ResponseStatusException(HttpStatus.NOT_FOUND));
        if (state.contentVersion() != edit.expectedVersion()) {
            throw new Conflict("STALE_VERSION", "Reload the listing before editing.", false);
        }
        if (!state.status().equals("DRAFT") && !state.status().equals("OFFLINE")) {
            throw new Conflict("LISTING_NOT_EDITABLE", "Only draft and offline listings can be edited.", false);
        }

        var old = content(id, state.contentVersion());
        var next = old.apply(changes);
        DraftRequest.validatePrice(next.priceMode(), next.priceCents());
        var categories = lockReferences(seller, next, old.photoIds());
        if (next.equals(old)) {
            return new Result(id, state.status(), state.contentVersion(), state.readVersion());
        }

        long version = state.contentVersion() + 1;
        long readVersion = state.readVersion() + 1;
        append(seller, id, version, next, categories);
        listings.advance(id);
        if (!old.photoIds().isEmpty()) {
            listings.supersede(id, state.contentVersion());
            listings.markHistoricalCandidates(id, state.contentVersion(), historyDays);
        }
        outbox.listingEvent(Ids.newId(), id, version, readVersion, state.expiryGeneration(),
                "ListingChanged", "CONTENT_EDITED", edit.correlationId());
        return new Result(id, state.status(), version, readVersion);
    }

    void validatePublication(UUID seller, UUID id, long version) {
        var draft = content(id, version);
        if (DraftRequest.blank(draft.title()) || DraftRequest.blank(draft.description())
                || draft.categoryId() == null || draft.suburbId() == null || draft.appearance() == null
                || draft.functionStatus() == null || draft.deliveryModes().isEmpty()
                || draft.priceMode() == null || draft.priceCents() == null) throw DraftRequest.invalid();
        if (("PARTIAL".equals(draft.functionStatus()) || "NOT_WORKING".equals(draft.functionStatus()))
                && DraftRequest.blank(draft.functionNote())) throw DraftRequest.invalid();
        DraftRequest.validatePrice(draft.priceMode(), draft.priceCents());
        if (!listings.currentImages(id, version)) throw DraftRequest.invalid();
        lockReferences(seller, draft, List.of());
        listings.retainPhotos(seller, draft.photoIds());
    }

    Draft content(UUID id, long version) {
        try {
            return json.readValue(listings.content(id, version), Draft.class);
        } catch (JsonProcessingException failure) {
            throw new DataRetrievalFailureException("Invalid stored draft.", failure);
        }
    }

    private String lockReferences(UUID seller, Draft draft, List<UUID> previous) {
        String categories = draft.categoryId() == null ? "" :
                listings.lockCategory(draft.categoryId()).orElseThrow(DraftRequest::invalid);
        if (draft.suburbId() != null && listings.lockSuburb(draft.suburbId()).isEmpty()) throw DraftRequest.invalid();

        // Lock one union in database ID order, including removed images shared with other listings.
        var ids = Stream.concat(previous.stream(), draft.photoIds().stream()).distinct().toList();
        if (!ids.isEmpty() && (listings.lockPhotos(seller, ids).size() != ids.size()
                || listings.readyCount(seller, ids) != ids.size())) throw DraftRequest.invalid();
        return categories;
    }

    private void append(UUID seller, UUID id, long version, Draft draft, String categories) {
        var vector = SearchText.document(draft.title(), draft.description(), categories);
        listings.insertVersion(id, version, draft, vector);
        var photos = draft.photoIds();
        if (photos.isEmpty()) return;
        listings.retainPhotos(seller, photos);
        for (int i = 0; i < photos.size(); i++) listings.bind(id, version, photos.get(i), i + 1);
    }
}
