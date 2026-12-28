import XCTest
@testable import WhereverCodeAgent

/// Direct-DM health decision, classifier-integrated
/// (mirror Android DmHealthDecisionTest): a soft verdict
/// from the pure classifier (blank page / no composer /
/// zero viewport after serial-recycle rebuild) must still
/// ask the page; only hard login/blocked verdicts fail
/// the round without asking.
final class DmHealthDecisionTests: XCTestCase {

    private func decisionFor(
        _ href: String,
        sameSite: Bool = true,
        composer: Bool = true,
        innerWidth: Int = 390,
        innerHeight: Int = 844
    ) -> DirectDmPolicy.HealthDecision {
        let classified = WebSeatHealthPolicy.classify(
            href: href,
            sameSite: sameSite,
            composer: composer,
            visibleComposer: composer,
            sendPresent: true,
            innerWidth: innerWidth,
            innerHeight: innerHeight)
        let health: WebSeatSession.Health
        switch classified {
        case .ok: health = .ok
        case .soft: health = .soft
        case .hardLogin: health = .hardLogin
        case .hardBlocked: health = .hardBlocked
        }
        return DirectDmPolicy.healthDecision(health)
    }

    func testSoftClassifierVerdictsStillAsk() {
        XCTAssertEqual(decisionFor("https://chatgpt.com/"), .ask)
        XCTAssertEqual(
            decisionFor("about:blank", sameSite: false,
                        composer: false), .ask)
        XCTAssertEqual(
            decisionFor("https://chatgpt.com/", composer: false),
            .ask)
        XCTAssertEqual(
            decisionFor("https://chatgpt.com/",
                        innerWidth: 0, innerHeight: 0), .ask)
    }

    func testHardClassifierVerdictsBlock() {
        XCTAssertEqual(
            decisionFor("https://chatgpt.com/auth/login"),
            .failLogin)
        XCTAssertEqual(
            decisionFor(
                "https://chatgpt.com/app-unavailable-in-region"),
            .failUnavailable)
    }
}
