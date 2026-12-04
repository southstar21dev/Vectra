package dev.southstar21.vectra.platform

import kotlinx.cinterop.ExperimentalForeignApi
import platform.Foundation.NSCachesDirectory
import platform.Foundation.NSSearchPathForDirectoriesInDomains
import platform.Foundation.NSURL
import platform.Foundation.NSUserDomainMask
import platform.UIKit.UIDocumentInteractionController
import platform.UIKit.UIDocumentInteractionControllerDelegateProtocol
import platform.UIKit.UIViewController
import platform.darwin.NSObject

/** Caches/opened-files: kept between launches, cleared by iOS when space runs low. */
internal fun iosFileCacheDir(): String? =
    (NSSearchPathForDirectoriesInDomains(NSCachesDirectory, NSUserDomainMask, true).firstOrNull() as? String)?.let { "$it/opened-files" }

/**
 * Shows the file in the system viewer (Quick Look: PDF, Word, PowerPoint, Excel, images), whose
 * share button opens it in another app; a type it can't show goes straight to the "Open in" menu.
 */
@OptIn(ExperimentalForeignApi::class)
internal fun iosOpenFile(path: String): Boolean {
    val host = topController() ?: return false
    val controller = UIDocumentInteractionController.interactionControllerWithURL(NSURL.fileURLWithPath(path))
    val delegate = PreviewHost(host)
    controller.delegate = delegate
    // The controller holds its delegate weakly and nothing else holds the controller: keep both while it shows.
    current = controller to delegate
    if (controller.presentPreviewAnimated(true)) return true
    val view = host.view
    return controller.presentOpenInMenuFromRect(view.bounds, inView = view, animated = true)
}

private var current: Pair<UIDocumentInteractionController, PreviewHost>? = null

private class PreviewHost(private val host: UIViewController) : NSObject(), UIDocumentInteractionControllerDelegateProtocol {
    override fun documentInteractionControllerViewControllerForPreview(controller: UIDocumentInteractionController): UIViewController = host

    override fun documentInteractionControllerDidEndPreview(controller: UIDocumentInteractionController) {
        current = null
    }

    override fun documentInteractionControllerDidDismissOpenInMenu(controller: UIDocumentInteractionController) {
        current = null
    }
}
