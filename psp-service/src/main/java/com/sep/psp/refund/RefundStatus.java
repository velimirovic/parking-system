package com.sep.psp.refund;

/** PENDING - salje se plugin-u, COMPLETED - novac je vracen, REJECTED - spoljni sistem je trajno odbio povracaj. */
public enum RefundStatus {
    PENDING,
    COMPLETED,
    REJECTED
}
