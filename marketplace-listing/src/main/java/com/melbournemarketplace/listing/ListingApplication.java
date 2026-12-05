package com.melbournemarketplace.listing;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.scheduling.annotation.EnableScheduling;

@SpringBootApplication
@EnableScheduling
public class ListingApplication {

    public static void main(String[] args) {
        SpringApplication.run(ListingApplication.class, args);
    }
}
