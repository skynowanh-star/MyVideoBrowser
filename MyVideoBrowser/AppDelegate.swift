import AVFoundation
import UIKit

/// Single source of truth for interface orientation. The app delegate
/// returns `lockMask` for the window, so forcing a single mask here
/// rotates the interface even when the user enabled Portrait
/// Orientation Lock in Control Center (the geometry request is an
/// explicit app request, not autorotation).
final class OrientationManager {
    static var lockMask: UIInterfaceOrientationMask = .portrait

    @MainActor
    static func force(_ mask: UIInterfaceOrientationMask, on vc: UIViewController) {
        lockMask = mask
        vc.setNeedsUpdateOfSupportedInterfaceOrientations()
        guard let scene = vc.view.window?.windowScene else { return }
        scene.requestGeometryUpdate(.iOS(interfaceOrientations: mask)) { _ in }
    }
}

@main
final class AppDelegate: UIResponder, UIApplicationDelegate {

    func application(
        _ application: UIApplication,
        didFinishLaunchingWithOptions launchOptions: [UIApplication.LaunchOptionsKey: Any]?
    ) -> Bool {
        configureAudioSession()
        return true
    }

    func application(
        _ application: UIApplication,
        supportedInterfaceOrientationsFor window: UIWindow?
    ) -> UIInterfaceOrientationMask {
        OrientationManager.lockMask
    }

    func application(
        _ application: UIApplication,
        configurationForConnecting connectingSceneSession: UISceneSession,
        options: UIScene.ConnectionOptions
    ) -> UISceneConfiguration {
        let configuration = UISceneConfiguration(
            name: "Default Configuration",
            sessionRole: connectingSceneSession.role
        )
        configuration.delegateClass = SceneDelegate.self
        return configuration
    }

    private func configureAudioSession() {
        do {
            let session = AVAudioSession.sharedInstance()
            try session.setCategory(.playback, mode: .moviePlayback, options: [])
            try session.setActive(true)
        } catch {
            // Audio session failure must not block the browser from launching.
            NSLog("MyVideoBrowser: AVAudioSession setup failed: %@", error.localizedDescription)
        }
    }
}
