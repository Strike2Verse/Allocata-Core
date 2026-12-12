package com.allocata.core.security;

import java.util.UUID;

import com.allocata.core.user.UserRole;

/**
 * Who is making the request, taken only from the verified login token. A controller gets it by
 * declaring a {@code CurrentUser} parameter.
 *
 * <p>Always take the tenant from here. A tenant id sent in a header, the URL or the body can be
 * typed by anyone, so trusting one would let a user read or change another tenant's data.
 */
public record CurrentUser(UUID userId, UUID tenantId, UserRole role) {
}
