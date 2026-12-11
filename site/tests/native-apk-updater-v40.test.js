import test from 'node:test';
import assert from 'node:assert/strict';
import {readFileSync} from 'node:fs';
const read=path=>readFileSync(new URL('../../'+path,import.meta.url),'utf8');
test('Android 4.0 integrates native in-app updater without changing other bridge actions',()=>{
 const kt=read('android/app/src/main/java/dev/nexbots/android/MainActivity.kt');
 for(const action of ['getAppVersion','installAppUpdate','googleSignIn','shareLink','downloadProject','openDownload','requestPushToken'])
  assert.match(kt,new RegExp('"' + action + '"'));
 assert.match(kt,/setOf\(base\)/);
 assert.match(kt,/uri\.path != "\/api\/app-release\/apk"/);
 assert.match(kt,/url\.scheme/);
 assert.match(kt,/length > 50L \* 1024L \* 1024L/);
 assert.match(kt,/DownloadManager\.Request\(uri\)/);
 assert.match(kt,/setDestinationInExternalFilesDir/);
 assert.match(kt,/getInstalledVersionCode\(|installedVersionCode\(\)/);
});
test('Android validates downloaded APK hash, application package, versionCode and same signing certificate',()=>{
 const kt=read('android/app/src/main/java/dev/nexbots/android/MainActivity.kt');
 for(const pattern of [/MessageDigest\.getInstance\("SHA-256"\)/,/sha != update\.sha256/,/archived\.packageName != packageName/,/actualCode != expectedVersion/,/PackageManager\.GET_SIGNING_CERTIFICATES/,/candidate\.toByteArray\(\)\.contentEquals\(actual\.toByteArray\(\)\)/,/FileProvider\.getUriForFile/,/Intent\.FLAG_GRANT_READ_URI_PERMISSION/])
  assert.match(kt,pattern);
});
test('APK installer requests permission and uses normal Android confirmation instead of silent install',()=>{
 const manifest=read('android/app/src/main/AndroidManifest.xml');
 const paths=read('android/app/src/main/res/xml/nexbots_file_paths.xml');
 const kt=read('android/app/src/main/java/dev/nexbots/android/MainActivity.kt');
 const gradle=read('android/app/build.gradle.kts');
 assert.match(manifest,/android\.permission\.REQUEST_INSTALL_PACKAGES/);
 assert.match(manifest,/android:name="androidx\.core\.content\.FileProvider"/);
 assert.match(manifest,/android:exported="false"/);
 assert.match(paths,/<external-files-path name="nexbots_apk_updates" path="Download\/"\/>/);
 assert.match(kt,/ACTION_MANAGE_UNKNOWN_APP_SOURCES/);
 assert.match(kt,/canRequestPackageInstalls\(\)/);
 assert.match(kt,/Intent\(Intent\.ACTION_VIEW\)/);
 assert.ok(Number(gradle.match(/versionCode\s*=\s*(\d+)/)?.[1])>=12,'Android build must support new links');
 assert.match(gradle,/versionName = "2"/);
});

test('Android requests runtime microphone consent for audio only and only on the official HTTPS site',()=>{
 const manifest=read('android/app/src/main/AndroidManifest.xml');
 const kt=read('android/app/src/main/java/dev/nexbots/android/MainActivity.kt');
 assert.match(manifest,/android\.permission\.RECORD_AUDIO/);
 assert.match(manifest,/android\.permission\.MODIFY_AUDIO_SETTINGS/);
 assert.doesNotMatch(manifest,/android\.permission\.CAMERA/);
 assert.match(kt,/override fun onPermissionRequest\(request: PermissionRequest\)/);
 assert.match(kt,/trustedMicrophoneOrigin\(request\.origin\)/);
 assert.match(kt,/trustedMicrophoneOrigin\(web\.url/);
 assert.match(kt,/uri\.scheme == "https" && uri\.host == domain/);
 assert.match(kt,/request\.resources\.contentEquals\(arrayOf\(PermissionRequest\.RESOURCE_AUDIO_CAPTURE\)\)/);
 assert.match(kt,/requestMicrophone\.launch\(Manifest\.permission\.RECORD_AUDIO\)/);
 assert.match(kt,/request\.grant\(arrayOf\(PermissionRequest\.RESOURCE_AUDIO_CAPTURE\)\)/);
 assert.doesNotMatch(kt,/request\.grant\(request\.resources\)/);
 assert.match(kt,/override fun onPermissionRequestCanceled/);
 assert.match(kt,/override fun onDestroy\(\) \{\s*cancelPendingMicrophone\(\)/);
});

test('private notifications are checked against the current account and calls expire',()=>{
 const service=read('android/app/src/main/java/dev/nexbots/android/NexbotsMessagingService.kt');
 const kt=read('android/app/src/main/java/dev/nexbots/android/MainActivity.kt');
 const gradle=read('android/app/build.gradle.kts');
 assert.match(service,/data\["recipientUid"\] != uid/);
 assert.match(service,/CATEGORY_CALL/);
 assert.match(service,/setTimeoutAfter/);
 assert.match(service,/VISIBILITY_PRIVATE/);
 assert.match(kt,/"setPushAccount"/);
 assert.match(kt,/mediaPlaybackRequiresUserGesture = false/);
 assert.match(gradle,/isMinifyEnabled = true/);
});

test('native calls offer separate answer and decline actions and verify one-time nonce',()=>{
 const service=read('android/app/src/main/java/dev/nexbots/android/NexbotsMessagingService.kt');
 const kt=read('android/app/src/main/java/dev/nexbots/android/MainActivity.kt');
 assert.match(service,/CATEGORY_CALL/);
 assert.match(service,/actionIntent\("answer"\)/);assert.match(service,/actionIntent\("decline"\)/);
 assert.match(service,/BigTextStyle\(\)\.bigText\(body\)/);
 assert.match(service,/setPublicVersion\(publicNotice\)/);
 assert.match(kt,/prefs\.getString\("call_action_nonce", ""\) != nonce/);
 assert.match(kt,/remove\("call_action_nonce"\)/);
 assert.match(kt,/"requestCallAction"/);assert.match(kt,/"nexbots-native-call-action"/);
 assert.match(kt,/"native-v3"/);
});

test('verified channel and group voice links remain on the official origin',()=>{
 const manifest=read('android/app/src/main/AndroidManifest.xml');const kt=read('android/app/src/main/java/dev/nexbots/android/MainActivity.kt');
 for(const path of ['/c/','/g/'])assert.ok(manifest.includes('android:pathPrefix="'+path+'"'));
 assert.ok(kt.includes('Regex("/(?:c|g)/[a-f0-9]{12}")'));assert.match(kt,/url\.host != domain/);assert.match(kt,/url\.scheme != "https"/);
});
