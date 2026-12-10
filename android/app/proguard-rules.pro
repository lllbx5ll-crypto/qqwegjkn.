# Keep app entry points and Android callbacks used by the manifest.
-keep class dev.nexbots.android.MainActivity { public <init>(); }
-keep class dev.nexbots.android.NexbotsMessagingService { public <init>(); }
