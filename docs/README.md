# WorldLoader

WorldLoader verwaltet zusätzliche Minecraft-Welten auf Paper und Folia. Die Welten liegen unter `<level-name>/dimensions/<dimension>/<welt>/`. Die Befehle sind über `/wl`, `/wloader` und `/worldloader` erreichbar.

Der Build benötigt Java 25 und Maven. `mvn verify` erzeugt das Plugin-JAR unter `target/`. Kopiere das JAR in das `plugins/`-Verzeichnis des Servers und starte den Server.

Für die vollständige Kompilierung gegen die API aus Paper 26.4.1 Build 94 verwende `mvn -Dpaper-api.version=26.4.1.build.94-beta clean verify`. Der Standardbuild verwendet die bestehende API-Basis für Paper und Folia. Das WorldLoader-Datapack deckt die Datenpaketformate von 26.2 bis 26.4.1 ab.

- [Befehle und Berechtigungen](COMMANDS-PERMISSIONS.md)
- [Alte Welten importieren](FEATURES.md)
- [Schnittstellen](API.md)
