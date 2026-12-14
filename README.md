# AccountSystem (prototipo)

Plugin Paper per account interni al server. Comandi:
- `/register <password> <password>` crea un account con il nome Minecraft attuale.
- `/login <password>` accede.
- `/logout` termina la sessione.

**Note:** l’account coincide con il nome Minecraft. Inventario e posizione sono quelli salvati dal server. Metti `commands.log: false` in `spigot.yml`, altrimenti le password finiscono nei log. Non usare password riutilizzate altrove.

Build: `mvn package`. Artefatto: `target/AccountSystem-1.0.0.jar`.
