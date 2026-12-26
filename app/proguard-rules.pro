# Keep JNI bridge classes and native methods
-keep class com.astro.eyepiece.isp.AstroIspBridge {
    native <methods>;
}
-keep class com.astro.eyepiece.recorder.SerRecorderBridge {
    native <methods>;
}

# Keep libausbc / libuvc classes, fields, and methods accessed via reflection
# in UvcEyepieceController (mUvcCamera, mNativePtr, mExposureMin, mExposureMax,
# nativeUpdateExposureLimit, nativeSetExposureMode, nativeSetExposure)
-keep class com.jiangdg.ausbc.camera.CameraUVC {
    *;
}
-keep class com.jiangdg.uvc.UVCCamera {
    *;
}
-keep class com.jiangdg.usb.** {
    *;
}
