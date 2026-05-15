/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.springbootkafka;

import static org.junit.jupiter.api.Assertions.*;
import org.junit.jupiter.api.Test;

class QuickstartAppTest {

    @Test
    void main_class_exists() throws NoSuchMethodException {
        QuickstartApp.class.getDeclaredMethod("main", String[].class);
    }

    @Test
    void payment_service_inner_class_exists() {
        assertNotNull(QuickstartApp.PaymentService.class);
    }

    @Test
    void outbox_payment_service_inner_class_exists() {
        assertNotNull(QuickstartApp.OutboxPaymentService.class);
    }

    @Test
    void outbox_method_carries_carve_outbox_producer_annotation() throws NoSuchMethodException {
        var method = QuickstartApp.OutboxPaymentService.class
                .getDeclaredMethod("recordPaymentWithOutbox", String.class, long.class);
        var ann = method.getAnnotation(
                io.carvetrace.sdk.pro.spring.outbox.CarveOutboxProducer.class);
        assertNotNull(ann, "outbox method MUST carry @CarveOutboxProducer");
        assertEquals("payments", ann.producerId());
        assertEquals("payment.processed", ann.eventType());
    }
}
