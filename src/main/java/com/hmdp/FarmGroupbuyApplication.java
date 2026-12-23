package com.hmdp;

import org.mybatis.spring.annotation.MapperScan;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.context.annotation.EnableAspectJAutoProxy;
import org.springframework.scheduling.annotation.EnableScheduling;

@EnableScheduling
@EnableAspectJAutoProxy
@MapperScan("com.hmdp.mapper")
@SpringBootApplication
public class FarmGroupbuyApplication {

    public static void main(String[] args) {
        SpringApplication.run(FarmGroupbuyApplication.class, args);
    }

}
