package com.sep.qrplugin;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.ConfigurationPropertiesScan;
import org.springframework.scheduling.annotation.EnableScheduling;

/**
 * Plugin za placanje IPS QR kodom. Implementira isti ugovor kao ostali plugin-ovi PSP-a
 * ({@code POST /payments}) i posreduje izmedju PSP Core-a i banke prodavca (Acquirer). Tok je isti kao kod
 * kartice, osim koraka 4: banka umesto forme za karticu prikazuje IPS QR kod, a kupac placa iz mobilne
 * aplikacije banke.
 */
@SpringBootApplication
@ConfigurationPropertiesScan
@EnableScheduling
public class QrPluginApplication {

    public static void main(String[] args) {
        SpringApplication.run(QrPluginApplication.class, args);
    }
}
