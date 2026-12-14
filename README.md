# AccountSystem (prototipo)

Plugin Paper per account interni al server. Comandi:
- `/register <account> <password> <password>` crea un account.
- `/login <account> <password>` accede da qualsiasi nome Minecraft.
- `/logout` termina la sessione.

**Note:** inventario, ender chest, esperienza e posizione seguono l’account. Dai OP solo a nomi registrati come account. Metti `commands.log: false` in `spigot.yml`, altrimenti le password finiscono nei log. Non usare password riutilizzate altrove.

Build: `mvn package`. Artefatto: `target/AccountSystem-1.1.0.jar`.
