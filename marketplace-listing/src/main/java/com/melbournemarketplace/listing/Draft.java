package com.melbournemarketplace.listing;

import java.util.List;
import java.util.UUID;

public record Draft(String title, String description, UUID categoryId, UUID suburbId,
                    String priceMode, Long priceCents, String appearance, String functionStatus,
                    String functionNote, List<String> deliveryModes, String brand, String model,
                    Long originalPriceCents, List<UUID> photoIds) {

    // Explicit JSON null is invalid. Only omissions reach this method as null.
    public Draft apply(Draft patch) {
        return new Draft(
                patch.title != null ? patch.title : title,
                patch.description != null ? patch.description : description,
                patch.categoryId != null ? patch.categoryId : categoryId,
                patch.suburbId != null ? patch.suburbId : suburbId,
                patch.priceMode != null ? patch.priceMode : priceMode,
                patch.priceCents != null ? patch.priceCents : priceCents,
                patch.appearance != null ? patch.appearance : appearance,
                patch.functionStatus != null ? patch.functionStatus : functionStatus,
                patch.functionNote != null ? patch.functionNote : functionNote,
                patch.deliveryModes != null ? patch.deliveryModes : deliveryModes,
                patch.brand != null ? patch.brand : brand,
                patch.model != null ? patch.model : model,
                patch.originalPriceCents != null ? patch.originalPriceCents : originalPriceCents,
                patch.photoIds != null ? patch.photoIds : photoIds);
    }
}
