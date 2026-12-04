package com.aoker.platform;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;

@SpringBootApplication
@MapperScan("com.aoker.platform")
public class PlatformApiApplication {
    public static void main(String[] args) { SpringApplication.run(PlatformApiApplication.class, args); }
}
