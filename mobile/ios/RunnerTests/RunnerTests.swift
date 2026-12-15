import XCTest
@testable import Runner

final class RunnerTests: XCTestCase {
    func testVersionComparisonUsesNumericComponents() {
        XCTAssertEqual(MobileVersion.compare("1.14.1", "1.9.9"), .orderedDescending)
        XCTAssertEqual(MobileVersion.compare("1.14.1", "2.0.0"), .orderedAscending)
        XCTAssertEqual(MobileVersion.compare("v1.14.1-build", "1.14.1"), .orderedSame)
    }
}
