package org.example.gatewayservice.ledger;

/**
 * The currencies a client may ask for. The generated protobuf enum can't be used for input: it also has constants
 * for "not set" and "unknown", and the latter can't even be sent.
 */
public enum Currency {
    USD, EUR, RON
}
