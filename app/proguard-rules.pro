# Keep generated Protobuf lite messages
-keep class com.oilij.lantvremote.proto.** { *; }

# Keep BouncyCastle X.509 CertificateFactory classes loaded dynamically by BouncyCastleProvider
-keep class org.bouncycastle.jcajce.provider.asymmetric.x509.** { *; }
-keep class org.bouncycastle.jcajce.provider.asymmetric.rsa.** { *; }

# Keep Quick Settings TileService entry point
-keep class com.oilij.lantvremote.ui.RemoteTileService { *; }

# Suppress BouncyCastle and JDK optional API warnings
-dontwarn org.bouncycastle.**
-dontwarn javax.naming.**
-dontwarn java.lang.management.**
