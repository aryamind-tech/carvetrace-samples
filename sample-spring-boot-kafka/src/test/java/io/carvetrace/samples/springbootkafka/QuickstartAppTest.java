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
}
