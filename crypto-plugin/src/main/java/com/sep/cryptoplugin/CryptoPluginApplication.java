package com.sep.cryptoplugin;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Plugin za placanje kriptovalutom (Bitcoin testnet4). Implementira isti ugovor kao ostali plugin-ovi PSP-a
 * ({@code POST /payments}, {@code GET /payments/{id}}, {@code POST /refunds}), ali spoljni sistem nije banka nego
 * blockchain: plugin za svako placanje pravi posebnu adresu i sam prati uplate na njoj.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class CryptoPluginApplication {

    public static void main(String[] args) {
        SpringApplication.run(CryptoPluginApplication.class, args);
    }
}
