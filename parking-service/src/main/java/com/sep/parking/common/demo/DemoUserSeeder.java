package com.sep.parking.common.demo;

import com.sep.parking.user.User;
import com.sep.parking.user.UserRepository;
import com.sep.parking.vehicle.PlateFormat;
import com.sep.parking.vehicle.Vehicle;
import com.sep.parking.vehicle.VehicleRepository;
import java.time.Clock;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import lombok.extern.slf4j.Slf4j;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Component;
import org.springframework.transaction.annotation.Transactional;

/**
 * Demo nalozi korisnika parking sistema (za razvoj i odbranu). Svaki ima po jedno vozilo.
 * Isključuje se sa DEMO_DATA_ENABLED=false. Postojeći nalozi se ne menjaju.
 */
@Slf4j
@Component
public class DemoUserSeeder implements ApplicationRunner {

    /** Zajednička lozinka demo naloga. */
    static final String PASSWORD = "Parking-2026!";

    private record DemoUser(String email, String firstName, String lastName, String phone, String plate,
                            String brand, String model) {
    }

    private static final List<DemoUser> USERS = List.of(
            new DemoUser("marija.kovacevic@maluvufy.rs", "Marija", "Kovačević", "+381 64 111 2233",
                    "NS 123-AB", "Volkswagen", "Golf 5"),
            new DemoUser("luka.petrovic@maluvufy.rs", "Luka", "Petrović", "+381 63 222 3344",
                    "NS 456-CD", "Škoda", "Octavia"),
            new DemoUser("jelena.savic@maluvufy.rs", "Jelena", "Savić", "+381 65 333 4455",
                    "NS 789-EF", "Opel", "Astra"));

    private final UserRepository users;
    private final VehicleRepository vehicles;
    private final PasswordEncoder passwordEncoder;
    private final Clock clock;
    private final boolean enabled;

    public DemoUserSeeder(UserRepository users, VehicleRepository vehicles, PasswordEncoder passwordEncoder,
                          Clock clock, @Value("${app.demo-data.enabled:true}") boolean enabled) {
        this.users = users;
        this.vehicles = vehicles;
        this.passwordEncoder = passwordEncoder;
        this.clock = clock;
        this.enabled = enabled;
    }

    @Override
    @Transactional
    public void run(ApplicationArguments args) {
        if (!enabled) {
            return;
        }
        Instant now = clock.instant();
        for (DemoUser demo : USERS) {
            if (users.existsByEmail(demo.email())) {
                continue;
            }
            User user = new User();
            user.setId(UUID.randomUUID());
            user.setEmail(demo.email());
            user.setPasswordHash(passwordEncoder.encode(PASSWORD));
            user.setFirstName(demo.firstName());
            user.setLastName(demo.lastName());
            user.setPhone(demo.phone());
            user.setCreatedAt(now);
            users.save(user);

            PlateFormat.Plate plate = PlateFormat.parse(demo.plate());
            Vehicle vehicle = new Vehicle();
            vehicle.setId(UUID.randomUUID());
            vehicle.setUser(user);
            vehicle.setPlate(plate.normalized());
            vehicle.setDisplayPlate(plate.display());
            vehicle.setBrand(demo.brand());
            vehicle.setModel(demo.model());
            vehicle.setDefaultVehicle(true);
            vehicle.setCreatedAt(now);
            vehicles.save(vehicle);
            log.info("Kreiran demo nalog {}", demo.email());
        }
    }
}
