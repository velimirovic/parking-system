-- Zone i lokacije se prebacuju iz Beograda u Novi Sad. Tarife, pravila i identifikatori ostaju isti,
-- pa postojece sesije i istorija ostaju ispravne.
UPDATE parking_zone SET area = 'Trg slobode, Zmaj Jovina', latitude = 45.255100, longitude = 19.845100 WHERE code = 'Z0';
UPDATE parking_zone SET area = 'Stari grad, Dunavska',     latitude = 45.256500, longitude = 19.850600 WHERE code = 'Z1';
UPDATE parking_zone SET area = 'Grbavica, Liman',          latitude = 45.243000, longitude = 19.842000 WHERE code = 'Z2';
UPDATE parking_zone SET area = 'Novo Naselje, Detelinara', latitude = 45.253000, longitude = 19.805000 WHERE code = 'Z3';

UPDATE parking_location l
   SET name = v.new_name, address = v.new_address
  FROM parking_zone z, (VALUES
        ('Z0', 'Trg Republike',            'Trg slobode',       'Trg slobode bb'),
        ('Z0', 'Knez Mihailova',           'Zmaj Jovina',       'Zmaj Jovina 12'),
        ('Z1', 'Kosančićev venac',         'Dunavska',          'Dunavska 10'),
        ('Z1', 'Kralja Petra',             'Katolička porta',   'Katolička porta 3'),
        ('Z1', 'Gospodar Jevremova',       'Trg mladenaca',     'Trg mladenaca 1'),
        ('Z2', 'Kalenić pijaca',           'Futoška pijaca',    'Futoška 63'),
        ('Z2', 'Bulevar kralja Aleksandra','Bulevar oslobođenja','Bulevar oslobođenja 81'),
        ('Z2', 'Tašmajdan',                'Liman 3',           'Bulevar Jovana Dučića 14'),
        ('Z3', 'Ušće',                     'Spens',             'Sutjeska 2'),
        ('Z3', 'Arena',                    'Štrand',            'Sunčani kej bb'),
        ('Z3', 'Zvezdara — Bulevar',       'Detelinara',        'Bulevar Evrope 20')
       ) AS v (zone_code, old_name, new_name, new_address)
 WHERE l.zone_id = z.id AND z.code = v.zone_code AND l.name = v.old_name;
