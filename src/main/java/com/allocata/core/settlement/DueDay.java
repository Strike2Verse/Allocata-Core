package com.allocata.core.settlement;

import java.time.LocalDate;
import java.util.UUID;

/** A day of one tenant that has charges and is not settled yet. */
public record DueDay(UUID tenantId, LocalDate day) {
}
