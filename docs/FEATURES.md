# Alte Minecraft-Welten importieren

Kopiere den Ordner einer gespeicherten Oberwelt in `plugins/WorldLoader/imports/`. Der klassische Java-Edition-Aufbau, etwa aus 1.8, enthält `level.dat` und Anvil-Regionen direkt im Weltordner.

```text
plugins/WorldLoader/imports/AlteMap/
  level.dat
  region/
    r.0.0.mca
```

Du kannst eine bereits auf dem Server vorhandene Dimension angeben. Falls sie noch keinen Ordner hat, lege sie mit `/wl create dimension LabyWorld` an. Gib danach Quellordner, Dimension und neuen Weltnamen an.

```text
/wl import world AlteMap LabyWorld:AlteLobby
```

Bei `level-name=world` liegt die Kopie unter `world/dimensions/labyworld/altelobby/`. Der Befehl und die Weltliste zeigen `LabyWorld:AlteLobby`. Für Ordner- und Zielnamen sind Buchstaben, Ziffern, Bindestrich und Unterstrich erlaubt.

Paper übernimmt das alte Format bei der ersten Ladung während des Imports. Folia übernimmt es beim nächsten vollständigen Serverneustart. Die Konvertierung erfolgt mit der nativen Weltmigration des Servers. Der Import erhält eine neue Weltidentität. Nether, End und Spielerdaten bleiben bei der Quelle. Vorhandene Zielordner werden geschützt, der Quellordner bleibt als Kopie des alten Weltstands erhalten.

Der Einzelimport benötigt als `storage.world-root` den `dimensions`-Ordner der in `server.properties` eingestellten Hauptwelt. Die Blacklist aus `config.yml` gilt auch beim Einzelimport.
