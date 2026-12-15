import Foundation
import XCTest
@testable import WhereverCodeAgent

final class HandRelayTransportTests: XCTestCase {
    func testFrameRoundTrip() throws {
        var input: InputStream?
        var output: OutputStream?
        Stream.getBoundStreams(withBufferSize: 65536, inputStream: &input, outputStream: &output)
        let inp = try XCTUnwrap(input); let out = try XCTUnwrap(output)
        inp.open(); out.open()
        try HandRelayTransport.writeFrame(out, kind: 3, body: Data("hello".utf8))
        let frame = try HandRelayTransport.readFrame(inp, timeoutSeconds: 2)
        XCTAssertEqual(frame.0, 3)
        XCTAssertEqual(String(data: frame.1, encoding: .utf8), "hello")
    }
    func testOversizeSendRejected() {
        var input: InputStream?
        var output: OutputStream?
        Stream.getBoundStreams(withBufferSize: 1024, inputStream: &input, outputStream: &output)
        output?.open()
        XCTAssertThrowsError(try HandRelayTransport.writeFrame(
            try XCTUnwrap(output), kind: 3,
            body: Data(count: 4 * 1024 * 1024 + 1024)))
    }
    func testReadTimeoutEnforced() throws {
        var input: InputStream?
        var output: OutputStream?
        Stream.getBoundStreams(withBufferSize: 1024, inputStream: &input, outputStream: &output)
        let inp = try XCTUnwrap(input)
        inp.open(); output?.open()
        let start = Date()
        XCTAssertThrowsError(try HandRelayTransport.readFrame(inp, timeoutSeconds: 0.3))
        XCTAssertLessThan(Date().timeIntervalSince(start), 2)
    }
    func testAuthErrorFlag() {
        let e = HandRelayTransport.RelayError(description: "x", isAuth: true)
        XCTAssertTrue(e.isAuth)
    }
}
