package org.example.paymentservice;

import org.example.paymentservice.review.ReviewTool;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

import java.util.Arrays;

@SuppressWarnings("java:S1118")
@SpringBootApplication
@EnableScheduling
@ConfigurationPropertiesScan
public class PaymentServiceApplication {

    static void main(String[] args) {
        if (args.length > 0 && args[0].equals("review")) {
            System.exit(ReviewTool.run(Arrays.copyOfRange(args, 1, args.length), System.out));
        }

        SpringApplication.run(PaymentServiceApplication.class, args);
    }

}
