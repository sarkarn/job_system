package com.nns.job.system;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class JobSystemApplication {

    public static void main(String[] args) {
        SpringApplication.run(JobSystemApplication.class, args);
    }
}
