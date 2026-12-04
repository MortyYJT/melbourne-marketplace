// Seller actions on one of their own listings. Both need the listing's current content version.
import {request} from '../api.js';

export const publishListing = item => request(`/api/v1/listings/${encodeURIComponent(item.id)}/publish`, 'POST', {expectedContentVersion: item.contentVersion});
export const unpublishListing = item => request(`/api/v1/listings/${encodeURIComponent(item.id)}/unpublish`, 'POST', {expectedContentVersion: item.contentVersion});
/** Only drafts and taken-down listings can be edited; an available one has to be taken down first. */
export const isEditable = item => item.status === 'DRAFT' || item.status === 'OFFLINE';
