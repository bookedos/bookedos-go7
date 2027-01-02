#!/bin/bash
# SPDX-License-Identifier: AGPL-3.0-only
# Does the status bar leave a full-screen page again after a pop-up notification? BOOKEDOS_SERIAL=<serial> bash tools/bar_check.sh [--build-only]
# A tiny app, made here and taken off again, shows an empty full-screen page of its own (no book is opened) and posts three
# pop-ups. BookedOS keeps the shade blocked and Android then shows no pop-up at all, so the block is lifted for each and put
# back while the pop-up is up: the case that left the bar on for good until 1.1.16. Good: "on 1, gone 0" three times.
set -e; A="adb -s ${BOOKEDOS_SERIAL:?set it to the adb serial of the device}"
export JAVA_HOME="/Applications/Android Studio.app/Contents/jbr/Contents/Home"; SDK="$HOME/Library/Android/sdk"; export PATH="$JAVA_HOME/bin:$SDK/platform-tools:$PATH"
JAR=$(ls -d "$SDK"/platforms/android-*/android.jar | sort -V | tail -1); BT=$(dirname "$(ls -d "$SDK"/build-tools/*/d8 | sort -V | tail -1)"); T=$(mktemp -d); trap 'rm -rf "$T"' EXIT; cd "$T"
cat > Pop.java <<'J'
package t.pop; import android.app.*; import android.content.*;
public class Pop extends BroadcastReceiver { public void onReceive(Context c, Intent i) {
  NotificationManager n = c.getSystemService(NotificationManager.class); int id = i.getIntExtra("n", 1);
  n.createNotificationChannel(new NotificationChannel("p", "Practice", NotificationManager.IMPORTANCE_HIGH));
  n.notify(id, new Notification.Builder(c, "p").setSmallIcon(android.R.drawable.ic_dialog_info).setContentTitle("Practice " + id).setContentText("A practice pop-up").build()); } }
J
cat > Page.java <<'J'
package t.pop; import android.app.*; import android.os.*; import android.view.*;
public class Page extends Activity { protected void onCreate(Bundle b) { super.onCreate(b); View v = new View(this); v.setBackgroundColor(-1); setContentView(v);
  getWindow().addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON); getWindow().getInsetsController().hide(WindowInsets.Type.systemBars()); } }
J
echo '<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="t.pop"><uses-sdk android:minSdkVersion="30" android:targetSdkVersion="34"/><uses-permission android:name="android.permission.POST_NOTIFICATIONS"/><application android:label="Practice"><activity android:name=".Page" android:exported="true"/><receiver android:name=".Pop" android:exported="true"/></application></manifest>' > AndroidManifest.xml
javac -nowarn -source 11 -target 11 -cp "$JAR" -d o Pop.java Page.java 2>/dev/null; "$BT/d8" --min-api 30 --lib "$JAR" --output . o/t/pop/*.class
"$BT/aapt2" link -I "$JAR" --manifest AndroidManifest.xml -o p0.apk; zip -q p0.apk classes.dex; "$BT/zipalign" -f 4 p0.apk pop.apk
"$BT/apksigner" sign --ks ~/.android/debug.keystore --ks-pass pass:android pop.apk; echo "practice app built"
[ "$1" = --build-only ] && exit 0
undo() { $A shell 'cmd statusbar send-disable-flag statusbar-expansion quick-settings; am force-stop t.pop' </dev/null; $A uninstall t.pop </dev/null; rm -rf "$T"; }; trap undo EXIT
$A install -g pop.apk </dev/null > /dev/null
$A shell 'f() { dumpsys window | grep -c "forciblyShownTypes=statusBars"; }; am start -n t.pop/.Page > /dev/null; sleep 3; dumpsys window | grep mCurrentFocus
for i in 1 2 3; do cmd statusbar send-disable-flag quick-settings; am broadcast --include-stopped-packages --receiver-foreground -n t.pop/.Pop --ei n $i > /dev/null; sleep 1.2; u=$(f)
cmd statusbar send-disable-flag statusbar-expansion quick-settings; sleep 8; echo "pop-up $i: on $u, gone $(f)"; done' </dev/null
