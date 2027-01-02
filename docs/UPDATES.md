# Updates

## On the device

Settings > System > System updates. The device checks once a day on Wi-Fi when the battery is above 30% or it is
charging, and the Quick Panel shows a line when an update is ready. Every device gets the same updates.

Small updates replace only the parts that changed. Full system updates are written to the device's spare system
copy while you keep using it, then the device restarts into the new one. If the new system fails to start twice,
the device puts the previous one back by itself.

## From a computer

Devices already on BookedOS 1.0.1 or later can be updated from a computer with Chrome or Edge:

1. Plug the device in. USB debugging is already on in BookedOS: pull down the notifications, tap "Charging this device
   via USB" and choose File transfer.
2. Open https://ota.bookedos.dev/ on the computer, plug the device in and click Connect.
3. Approve the computer on the device. If the device does not ask, pull down its notifications, tap "Charging this
   device via USB" and choose File transfer; the question then appears. The page asks the device which update it qualifies for and shows it.
4. Click Install. The page copies the update to the device; the device checks the signature and every hash itself
   before installing. A pulled cable resumes where it stopped.
5. Turn USB debugging off afterwards.

## How updates are protected

See SECURITY.md.
