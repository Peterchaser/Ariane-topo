# Ariane Topo

Application Android de topographie souterraine (spéléologie), utilisable sans réseau.
Le téléphone suit le trajet à l'estime (podomètre, boussole, baromètre) et construit
le squelette de la cavité station par station.

- Interface : `app/src/main/assets/index.html` (HTML/JS, s'ouvre aussi dans un navigateur en mode démo)
- Capteurs et fichiers : `app/src/main/java/fr/ariane/topo/MainActivity.java`
- Visée caméra (ARCore) : `app/src/main/java/fr/ariane/topo/ArShotActivity.java`
- Compilation : `./build.sh` (SDK Android requis, sans Gradle) → `ArianeTopo.apk`

Exports : Survex (.svx), Therion (.th), CSV, sauvegarde JSON.
