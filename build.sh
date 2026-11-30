#!/bin/bash
# Compile l'APK sans Gradle : aapt2 + javac + d8 + apksigner (avec la bibliothèque ARCore)
set -e
cd "$(dirname "$0")"
SDK=${ANDROID_HOME:-/home/user/sdk}
BT=$SDK/build-tools/35.0.0
JAR=$SDK/platforms/android-35/android.jar
M=app/src/main
O=out
ARV=1.54.0
AR=libs/arcore-$ARV
if [ ! -f $AR/classes.jar ]; then
  mkdir -p $AR
  curl -sfo $AR/core.aar https://dl.google.com/dl/android/maven2/com/google/ar/core/$ARV/core-$ARV.aar
  (cd $AR && unzip -qo core.aar)
fi
rm -rf $O && mkdir -p $O/gen $O/classes $O/dex $O/lib/arm64-v8a
$BT/aapt2 compile --dir $M/res -o $O/res.zip
$BT/aapt2 compile --dir $AR/res -o $O/res-arcore.zip
$BT/aapt2 link -o $O/base.apk -I $JAR --manifest $M/AndroidManifest.xml --java $O/gen -A $M/assets \
  --extra-packages com.google.ar.core --auto-add-overlay \
  --min-sdk-version 29 --target-sdk-version 35 --version-code ${VC:-1} --version-name ${VN:-0.1} $O/res-arcore.zip $O/res.zip
javac --release 17 -nowarn -cp $JAR:$AR/classes.jar -d $O/classes $(find $M/java $O/gen -name '*.java')
$BT/d8 --lib $JAR --min-api 29 --output $O/dex $(find $O/classes -name '*.class') $AR/classes.jar
cp $AR/jni/arm64-v8a/*.so $O/lib/arm64-v8a/
cp $O/base.apk $O/unsigned.apk
(cd $O/dex && zip -q ../unsigned.apk classes*.dex)
(cd $O && zip -qr unsigned.apk lib)
$BT/zipalign -f 4 $O/unsigned.apk $O/aligned.apk
[ -f ariane.keystore ] || keytool -genkeypair -keystore ariane.keystore -storepass ariane -keypass ariane \
  -alias ariane -keyalg RSA -keysize 2048 -validity 10000 -dname "CN=Ariane Topo" >/dev/null 2>&1
$BT/apksigner sign --ks ariane.keystore --ks-pass pass:ariane --key-pass pass:ariane --out ArianeTopo.apk $O/aligned.apk
echo "OK -> $(pwd)/ArianeTopo.apk"
