package com.ledgercore.api.dto;

import com.ledgercore.user.Role;
import jakarta.validation.constraints.NotNull;

/**
 * Admin request to change a non-admin user's role between CUSTOMER and ANALYST.
 */
public record ChangeUserRoleRequest(
        @NotNull(message = "role must not be null")
        Role role
) {}
