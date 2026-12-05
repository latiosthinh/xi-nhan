package dev.xperia.aidock.kiosk

import android.app.admin.DeviceAdminReceiver

/**
 * Device-admin component referenced by [android.app.device_admin] meta-data
 * (res/xml/device_admin.xml). Enrollment happens out-of-band via
 * scripts/Install-Dock.ps1 (`dpm set-device-owner`); this class only exists
 * so the component name resolves.
 */
class DeviceAdminReceiver : DeviceAdminReceiver()
