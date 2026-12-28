package com.ledgerly.risk;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * Request body to approve or reject a flagged review queue item with a required reason (PRD R6).
 */
public record ReviewDecisionRequest(
    @NotBlank(message = "Decision reason must not be blank")
    @Size(max = 500, message = "Decision reason must not exceed 500 characters")
    String reason
) {
}
