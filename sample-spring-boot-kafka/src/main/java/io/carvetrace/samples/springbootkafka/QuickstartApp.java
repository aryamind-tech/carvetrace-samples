/*
 * Copyright (c) 2026 Aryamind SARL
 * Licensed under the Apache License, Version 2.0
 */
package io.carvetrace.samples.springbootkafka;

import io.carvetrace.sdk.annotations.CarveProducer;
import org.springframework.boot.CommandLineRunner;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.stereotype.Component;

@SpringBootApplication
public class QuickstartApp {
    public static void main(String[] args) {
        SpringApplication.run(QuickstartApp.class, args);
    }

    @Component
    public static class PaymentService {
        @CarveProducer
        public void recordPayment(byte[] payload) {
            System.out.println("Recorded payment, " + payload.length + " bytes");
            // SDK auto-signs + chains via the Spring starter's BeanPostProcessor
        }
    }
}
