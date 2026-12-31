package com.openfashion.ledgerservice.core.exceptions;

import java.util.UUID;

public class MissingReserveException extends RuntimeException {
    public MissingReserveException(UUID referenceId) {
        super("No posted reserve to release for withdrawal: " + referenceId);
    }
}
