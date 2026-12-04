package dev.southstar21.vectra.platform

import dev.southstar21.vectra.core.platform.DeviceLinking
import dev.southstar21.vectra.core.platform.QrScan
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.ObjCAction
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import platform.AVFoundation.AVAuthorizationStatusAuthorized
import platform.AVFoundation.AVAuthorizationStatusNotDetermined
import platform.AVFoundation.AVCaptureConnection
import platform.AVFoundation.AVCaptureDevice
import platform.AVFoundation.AVCaptureDeviceInput
import platform.AVFoundation.AVCaptureMetadataOutput
import platform.AVFoundation.AVCaptureMetadataOutputObjectsDelegateProtocol
import platform.AVFoundation.AVCaptureOutput
import platform.AVFoundation.AVCaptureSession
import platform.AVFoundation.AVCaptureVideoPreviewLayer
import platform.AVFoundation.AVLayerVideoGravityResizeAspectFill
import platform.AVFoundation.AVMediaTypeVideo
import platform.AVFoundation.AVMetadataMachineReadableCodeObject
import platform.AVFoundation.AVMetadataObjectTypeQRCode
import platform.AVFoundation.authorizationStatusForMediaType
import platform.AVFoundation.requestAccessForMediaType
import platform.AuthenticationServices.ASPresentationAnchor
import platform.AuthenticationServices.ASWebAuthenticationPresentationContextProvidingProtocol
import platform.AuthenticationServices.ASWebAuthenticationSession
import platform.Foundation.NSProcessInfo
import platform.Foundation.iOSAppOnMac
import platform.Foundation.NSSelectorFromString
import platform.Foundation.NSURL
import platform.UIKit.UIButton
import platform.UIKit.UIButtonTypeClose
import platform.UIKit.UIControlEventTouchUpInside
import platform.UIKit.UIDevice
import platform.UIKit.UIModalPresentationFullScreen
import platform.UIKit.UIViewController
import platform.UIKit.UIWindow
import platform.darwin.DISPATCH_QUEUE_PRIORITY_DEFAULT
import platform.darwin.NSObject
import platform.darwin.dispatch_async
import platform.darwin.dispatch_get_global_queue
import platform.darwin.dispatch_get_main_queue
import kotlin.coroutines.resume

/**
 * iOS linking: the device's model name, a camera scanner (AVFoundation) for another device's
 * pairing code, and ASWebAuthenticationSession for a Moodle university sign-in (it keeps the
 * `moodlemobile://` redirect for Vectra even when the Moodle app is installed).
 */
class IosDeviceLinking : DeviceLinking {
    private val onMac: Boolean get() = NSProcessInfo.processInfo.iOSAppOnMac

    override val deviceName: String get() = if (onMac) "Mac" else UIDevice.currentDevice.model

    override val devicePlatform: String get() = if (onMac) "mac" else "ios"

    override suspend fun scanQr(): QrScan = withContext(Dispatchers.Main) {
        if (!cameraAllowed()) return@withContext QrScan.CameraDenied
        val host = topController() ?: return@withContext QrScan.Unavailable
        suspendCancellableCoroutine { cont ->
            val scanner = QrScanner { result -> if (cont.isActive) cont.resume(result) }
            if (!scanner.present(host)) {
                cont.resume(QrScan.Unavailable)
                return@suspendCancellableCoroutine
            }
            cont.invokeOnCancellation { dispatch_async(dispatch_get_main_queue()) { scanner.finish(QrScan.Cancelled) } }
        }
    }

    private suspend fun cameraAllowed(): Boolean = when (AVCaptureDevice.authorizationStatusForMediaType(AVMediaTypeVideo)) {
        AVAuthorizationStatusAuthorized -> true
        AVAuthorizationStatusNotDetermined -> suspendCancellableCoroutine { cont ->
            AVCaptureDevice.requestAccessForMediaType(AVMediaTypeVideo) { granted ->
                dispatch_async(dispatch_get_main_queue()) { if (cont.isActive) cont.resume(granted) }
            }
        }
        else -> false
    }

    override suspend fun browserSignIn(url: String, callbackScheme: String): String? = withContext(Dispatchers.Main) {
        val target = NSURL.URLWithString(url) ?: return@withContext null
        suspendCancellableCoroutine { cont ->
            val anchor = AnchorProvider()
            val session = ASWebAuthenticationSession(uRL = target, callbackURLScheme = callbackScheme) { callback, _ ->
                // Held until the sheet closes; the session keeps only a weak reference to it.
                anchor.hashCode()
                if (cont.isActive) cont.resume(callback?.absoluteString)
            }
            session.presentationContextProvider = anchor
            // A shared session lets a sign-in the browser already has carry over.
            session.prefersEphemeralWebBrowserSession = false
            if (!session.start()) cont.resume(null)
            cont.invokeOnCancellation { dispatch_async(dispatch_get_main_queue()) { session.cancel() } }
        }
    }
}

private class AnchorProvider : NSObject(), ASWebAuthenticationPresentationContextProvidingProtocol {
    override fun presentationAnchorForWebAuthenticationSession(session: ASWebAuthenticationSession): ASPresentationAnchor =
        keyWindow() ?: UIWindow()
}

internal fun topController(): UIViewController? {
    var top = keyWindow()?.rootViewController ?: return null
    while (true) top = top.presentedViewController ?: return top
}

/** A full-screen camera that closes on the first QR code it reads, or on its close button. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
private class QrScanner(private val onResult: (QrScan) -> Unit) : NSObject(), AVCaptureMetadataOutputObjectsDelegateProtocol {
    private val session = AVCaptureSession()
    private val controller = UIViewController()
    private var done = false

    fun present(host: UIViewController): Boolean {
        val camera = AVCaptureDevice.defaultDeviceWithMediaType(AVMediaTypeVideo) ?: return false
        val input = AVCaptureDeviceInput.deviceInputWithDevice(camera, null) ?: return false
        if (!session.canAddInput(input)) return false
        session.addInput(input)
        val output = AVCaptureMetadataOutput()
        if (!session.canAddOutput(output)) return false
        session.addOutput(output)
        output.setMetadataObjectsDelegate(this, dispatch_get_main_queue())
        output.metadataObjectTypes = listOf(AVMetadataObjectTypeQRCode)

        val view = controller.view
        val preview = AVCaptureVideoPreviewLayer(session = session)
        preview.videoGravity = AVLayerVideoGravityResizeAspectFill
        preview.frame = view.bounds
        view.layer.addSublayer(preview)
        val close = UIButton.buttonWithType(UIButtonTypeClose)
        close.addTarget(this, NSSelectorFromString("close"), UIControlEventTouchUpInside)
        close.translatesAutoresizingMaskIntoConstraints = false
        view.addSubview(close)
        close.topAnchor.constraintEqualToAnchor(view.safeAreaLayoutGuide.topAnchor, 12.0).active = true
        close.trailingAnchor.constraintEqualToAnchor(view.safeAreaLayoutGuide.trailingAnchor, -16.0).active = true
        controller.modalPresentationStyle = UIModalPresentationFullScreen
        host.presentViewController(controller, animated = true) {
            preview.frame = view.bounds
        }
        dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) { session.startRunning() }
        return true
    }

    override fun captureOutput(output: AVCaptureOutput, didOutputMetadataObjects: List<*>, fromConnection: AVCaptureConnection) {
        val text = didOutputMetadataObjects.firstNotNullOfOrNull { (it as? AVMetadataMachineReadableCodeObject)?.stringValue } ?: return
        finish(QrScan.Code(text))
    }

    @ObjCAction
    fun close() = finish(QrScan.Cancelled)

    fun finish(result: QrScan) {
        if (done) return
        done = true
        dispatch_async(dispatch_get_global_queue(DISPATCH_QUEUE_PRIORITY_DEFAULT.toLong(), 0u)) { session.stopRunning() }
        controller.dismissViewControllerAnimated(true, null)
        onResult(result)
    }
}
