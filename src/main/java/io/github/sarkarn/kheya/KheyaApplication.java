package io.github.sarkarn.kheya;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;

@SpringBootApplication
@ConfigurationPropertiesScan
public class KheyaApplication {

    public static void main(String[] args) {
        SpringApplication.run(KheyaApplication.class, args);
    }
}
