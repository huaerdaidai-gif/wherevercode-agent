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
            body: Data(count: 4 * 1024 * 1024)))
    }
    func testOversizeReceiveHeaderRejected() throws {
        // Length field 4_194_305 (cap + 1) must be rejected on read;
        // the cap itself is exactly 4 * 1024 * 1024.
        var input: InputStream?
        var output: OutputStream?
        Stream.getBoundStreams(withBufferSize: 1024, inputStream: &input, outputStream: &output)
        let inp = try XCTUnwrap(input); let out = try XCTUnwrap(output)
        inp.open(); out.open()
        let len = 4 * 1024 * 1024 + 1
        let header = Data([UInt8((len >> 24) & 0xff), UInt8((len >> 16) & 0xff),
                           UInt8((len >> 8) & 0xff), UInt8(len & 0xff)])
        _ = header.withUnsafeBytes { out.write($0.baseAddress!.assumingMemoryBound(to: UInt8.self), maxLength: header.count) }
        XCTAssertThrowsError(try HandRelayTransport.readFrame(inp, timeoutSeconds: 2))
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
