<p align="center"><img src="docs/icone.svg" width="96" alt="Icône Annex"></p>

# Annex

Transforme un téléphone Android en écran supplémentaire pour un Mac (ou n'importe quel ordinateur avec une sortie HDMI), à l'aide d'une clé de capture HDMI vers USB.

Le Mac voit la clé comme un **moniteur HDMI**. Le téléphone voit la même clé comme une **webcam USB (UVC)**. Annex lit ce flux vidéo et l'affiche en plein écran.

```
Mac ──HDMI──▶ clé de capture HDMI ──USB──▶ adaptateur OTG ──USB-C──▶ téléphone (Annex)
```

## Matériel

| Élément | Détail |
|---|---|
| Clé de capture HDMI vers USB | Modèle « HDMI Video Capture » à puce **MacroSilicon MS2109** (USB-A, environ 10 €). Testée et fonctionnelle |
| Adaptateur OTG | USB-A femelle vers USB-C mâle |
| Câble HDMI | Ou un adaptateur USB-C vers HDMI si le Mac n'a pas de port HDMI |
| Téléphone Android | Android 13 ou plus, avec le mode USB Host (presque tous les téléphones). Testé sur un CMF Phone 1 sous Android 16 |

Le téléphone n'a **pas** besoin de prendre en charge les caméras USB au niveau du système : Annex lit la clé directement.

## Installation

1. Télécharge `Annex.apk` depuis la page [Releases](../../releases).
2. Ouvre-le sur le téléphone et autorise l'installation depuis cette source.
3. Au premier lancement, accepte les permissions **Caméra** et **Micro**. Android les exige pour accéder à la vidéo et au son d'un périphérique USB. Annex n'utilise ni l'appareil photo ni le micro du téléphone.

## Utilisation

1. Branche le Mac sur la clé en HDMI, puis la clé sur le téléphone avec l'adaptateur OTG.
2. Android propose d'ouvrir Annex : choisis **Annex**, puis **Toujours**. Les fois suivantes, Annex s'ouvre toute seule, même téléphone verrouillé.
3. Sur le Mac : **Réglages Système → Écrans**. Sélectionne le nouvel écran, choisis **Étendre** (ou **Recopier**) et une résolution de **1920 × 1080**.

L'écran du téléphone reste allumé tant qu'Annex est ouverte.

### Réglages

Touche l'écran pour ouvrir le panneau, puis touche une ligne pour passer à la valeur suivante. Les choix sont mémorisés.

| Réglage | Valeurs |
|---|---|
| Résolution | Toutes celles annoncées par la clé (de 640 × 480 à 1920 × 1080 pour la MS2109) |
| Affichage | Image entière (bandes noires) ou Remplir l'écran (recadré) |
| Rotation | 0° ou 180°, si le téléphone est posé à l'envers |
| Images par seconde | Affiche un compteur en haut à gauche |
| Son | **Sur le téléphone** : le son du Mac sort par le haut-parleur du téléphone, ou par le casque ou l'appareil Bluetooth connecté, avec un curseur de volume. **Sur le Mac** : Annex coupe le son de son côté |

Pour que le son arrive au téléphone, choisis la clé comme sortie sur le Mac : **Réglages Système → Son → Sortie**. Pour garder le son sur le Mac, choisis plutôt ses haut-parleurs.

## Limites

- **Lecture seule** : le tactile ne contrôle pas le Mac.
- **Son légèrement décalé** par rapport à l'image, de quelques dizaines de millisecondes.
- **Environ 30 images par seconde en 1080p**, avec une latence de l'ordre de 100 à 200 ms (compression MJPEG dans la clé, puis décodage). C'est très bien pour une fenêtre de référence, de la musique, un chat ou de la doc, moins pour suivre un curseur rapide.
- Seules les clés qui envoient la vidéo en **MJPEG** sur un **endpoint bulk** sont prises en charge, ce qui est le cas de la MS2109 testée. Les clés en mode isochrone ne sont pas lues.

## Fonctionnement

Tout tient dans [`MainActivity.kt`](app/src/main/java/fr/rei/secondscreen/MainActivity.kt), sans bibliothèque ni code natif :

1. **Détection** : Annex cherche un périphérique USB avec une interface de classe vidéo (14). Le manifeste déclare un filtre USB pour qu'Android lance l'appli au branchement.
2. **Descripteurs** : `Uvc.mjpegFrames` lit les descripteurs bruts de la clé pour lister les tailles MJPEG proposées.
3. **Négociation UVC** : envoi de `PROBE` (SET puis GET), puis de `COMMIT`, avec le format et la taille choisis.
4. **Flux** : lecture de l'endpoint bulk avec `UsbDeviceConnection.bulkTransfer`. Chaque paquet commence par un en-tête UVC. Les données s'accumulent jusqu'au bit de fin de trame (EOF) ou au changement du bit FID.
5. **Son** : Android expose la partie audio de la clé comme une entrée « USB Device In ». Annex la lit avec `AudioRecord` et la rejoue avec `AudioTrack` en mode basse latence.
6. **Affichage** : chaque JPEG est décodé par `BitmapFactory`, en réutilisant le même bitmap, puis dessiné sur un `SurfaceView` avec un canevas matériel.

## Compiler

Il faut le SDK Android (API 35) et un JDK 17 ou 21.

```bash
./gradlew assembleDebug          # APK : app/build/outputs/apk/debug/app-debug.apk
./gradlew testDebugUnitTest      # test du lecteur de descripteurs UVC
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

Pour déboguer pendant que le port USB du téléphone est pris par la clé, passe adb en Wi-Fi tant que le téléphone est encore branché à l'ordinateur :

```bash
adb tcpip 5555
adb connect <ip-du-téléphone>:5555
```

L'APK publié est signé avec une clé de débogage : il suffit pour une installation manuelle, pas pour le Play Store.
