package com.ledgerly.risk;

/**
 * Thrown when an analyst or admin attempts to decide a review item that is already APPROVED or REJECTED.
 */
public class ReviewAlreadyDecidedException extends RuntimeException {

    public ReviewAlreadyDecidedException(long reviewItemId, ReviewStatus existingStatus) {
        super("Review item " + reviewItemId + " was already decided with status " + existingStatus);
    }
}
