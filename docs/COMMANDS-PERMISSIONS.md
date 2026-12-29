# Befehle und Berechtigungen

| Befehl | Berechtigung | Wirkung |
|---|---|---|
| `/wl create dimension <dimension>` | `worldloader.create.dimension` | Ziel-Dimension anlegen. |
| `/wl import world <quellordner> <dimension:neuer-weltname>` | `worldloader.import` | Eine alte eigenständige Oberwelt aus dem Importordner übernehmen. |
| `/wl import dimension <dimension> [air\|flat\|normal]` | `worldloader.import` | Bereits unter der Dimension liegende Welten registrieren. |
| `/wl list` | `worldloader.list` | Verwaltete Welten anzeigen. |
| `/wl tp <dimension:welt>` | `worldloader.teleport` | Zu einer verwalteten Welt teleportieren. |

`worldloader.*` enthält alle WorldLoader-Berechtigungen und wird standardmäßig an Operatoren vergeben. `worldloader.import` ist einzeln standardmäßig deaktiviert. Alle Befehle zeigt `/wl help` an.
