import Shared
import SwiftUI
import UIKit

/// The iOS shell. Everything the user sees is the shared Compose app (shared/), the same code
/// androidApp runs, except the tab bar, which is the system's (TabBarHost.swift).
@main
struct VectraIOSApp: App {
    @UIApplicationDelegateAdaptor(PushDelegate.self) private var pushDelegate

    init() {
        // Before start(): the first snapshot is published as soon as the schedule loads.
        IosWidgets.shared.attach(bridge: WidgetBridge())
        IosApp.shared.start()
    }

    var body: some Scene {
        WindowGroup {
            ComposeView()
                .ignoresSafeArea()
                .background(Color("LaunchBackground"))
                // Widget taps (vectra://open/schedule) land on the screen they show.
                .onOpenURL { IosApp.shared.openUrl(url: $0.absoluteString) }
        }
    }
}

/// APNs registration: the device token goes to the shared code, which stores it on this device's
/// row so the server can tell it about new sign-ins on the account.
final class PushDelegate: NSObject, UIApplicationDelegate {
    func application(_ application: UIApplication, didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]? = nil) -> Bool {
        application.registerForRemoteNotifications()
        return true
    }

    func application(_ application: UIApplication, didRegisterForRemoteNotificationsWithDeviceToken deviceToken: Data) {
        let hex = deviceToken.map { String(format: "%02x", $0) }.joined()
        IosPush.shared.setToken(hex: hex, sandbox: Self.usesSandbox)
    }

    /// Sideloaded builds have no push entitlement; they just never get a token.
    func application(_ application: UIApplication, didFailToRegisterForRemoteNotificationsWithError error: Error) {}

    /// Builds run from Xcode use the development APNs server; TestFlight and the App Store the
    /// production one. Only development builds carry a profile that says so.
    private static let usesSandbox: Bool = {
        #if targetEnvironment(simulator)
        return true
        #else
        guard let url = Bundle.main.url(forResource: "embedded", withExtension: "mobileprovision"),
              let data = try? Data(contentsOf: url),
              let text = String(data: data, encoding: .isoLatin1) else { return false }
        return text.range(of: "<key>aps-environment</key>\\s*<string>development</string>", options: .regularExpression) != nil
        #endif
    }()
}

private struct ComposeView: UIViewControllerRepresentable {
    func makeUIViewController(context: Context) -> UIViewController {
        RootViewController()
    }

    func updateUIViewController(_ uiViewController: UIViewController, context: Context) {}
}
