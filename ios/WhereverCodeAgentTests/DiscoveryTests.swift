import XCTest
@testable import WhereverCodeAgent

final class DiscoveryTests: XCTestCase {
    func testParseValidAnnouncement() {
        let json = """
        {"type":"wherevercode-platform","version":1,"name":"WhereverCode-Platform","base_url":"http://192.168.1.7:8765","requires_pairing":true}
        """
        let p = PlatformDiscovery.parseResponse(Data(json.utf8))
        XCTAssertEqual(p?.name, "WhereverCode-Platform")
        XCTAssertEqual(p?.baseURLString, "http://192.168.1.7:8765")
        XCTAssertEqual(p?.requiresPairing, true)
    }

    func testParseRejectsInvalid() {
        XCTAssertNil(PlatformDiscovery.parseResponse(Data("not json".utf8)))
        XCTAssertNil(PlatformDiscovery.parseResponse(Data("{\"type\":\"other\",\"version\":1,\"name\":\"X\",\"base_url\":\"http://192.168.1.7:8765\"}".utf8)))
        XCTAssertNil(PlatformDiscovery.parseResponse(Data("{\"type\":\"wherevercode-platform\",\"version\":2,\"name\":\"X\",\"base_url\":\"http://192.168.1.7:8765\"}".utf8)))
        XCTAssertNil(PlatformDiscovery.parseResponse(Data("{\"type\":\"wherevercode-platform\",\"version\":1,\"name\":\"\",\"base_url\":\"http://192.168.1.7:8765\"}".utf8)))
        XCTAssertNil(PlatformDiscovery.parseResponse(Data("{\"type\":\"wherevercode-platform\",\"version\":1,\"name\":\"X\",\"base_url\":\"ftp://example.com\"}".utf8)))
        XCTAssertNil(PlatformDiscovery.parseResponse(Data("{\"type\":\"wherevercode-platform\",\"version\":1,\"name\":\"X\"}".utf8)))
    }

    func testParseDefaultsRequiresPairing() {
        let json = "{\"type\":\"wherevercode-platform\",\"version\":1,\"name\":\"WhereverCode-Platform\",\"base_url\":\"http://192.168.1.7:8765\"}"
        XCTAssertEqual(PlatformDiscovery.parseResponse(Data(json.utf8))?.requiresPairing, true)
    }

    func testCodeValidation() {
        XCTAssertNil(PairingCodeInput.validate("pair_abc123"))
        XCTAssertNil(PairingCodeInput.validate("  pair_abc123  "))
        XCTAssertEqual(PairingCodeInput.validate(""), "请先输入配对码。")
        XCTAssertEqual(PairingCodeInput.validate("wrong_abc"), "配对码格式不对：应以 pair_ 开头，请向管理员确认。")
    }

    func testDiscoverLoopback() async {
        let responder = LoopbackResponder()
        guard let port = responder.start() else {
            XCTFail("loopback responder did not start")
            return
        }
        defer { responder.stop() }
        let found = await PlatformDiscovery().discover(timeout: 1.5, hosts: ["127.0.0.1"], port: port)
        XCTAssertEqual(found.count, 1)
        XCTAssertEqual(found.first?.name, "WhereverCode-Platform")
        XCTAssertEqual(found.first?.baseURLString, "http://127.0.0.1:8765")
    }
}

/// Minimal UDP responder for the loopback test: answers every datagram
/// with a canned announcement, on an ephemeral 127.0.0.1 port.
private final class LoopbackResponder {
    private var fd: Int32 = -1
    private var running = false

    func start() -> UInt16? {
        let sock = socket(AF_INET, SOCK_DGRAM, IPPROTO_UDP)
        guard sock >= 0 else { return nil }
        var addr = sockaddr_in()
        addr.sin_len = UInt8(MemoryLayout<sockaddr_in>.size)
        addr.sin_family = sa_family_t(AF_INET)
        addr.sin_port = 0
        addr.sin_addr = in_addr(s_addr: inet_addr("127.0.0.1"))
        let bound = withUnsafePointer(to: &addr) { ptr in
            ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                bind(sock, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
            }
        }
        guard bound == 0 else { close(sock); return nil }
        var actual = sockaddr_in()
        var len = socklen_t(MemoryLayout<sockaddr_in>.size)
        withUnsafeMutablePointer(to: &actual) { ptr in
            _ = ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                getsockname(sock, $0, &len)
            }
        }
        var tv = timeval(tv_sec: 0, tv_usec: 200_000)
        setsockopt(sock, SOL_SOCKET, SO_RCVTIMEO, &tv, socklen_t(MemoryLayout<timeval>.size))
        fd = sock
        running = true
        let t = Thread {
            var buffer = [UInt8](repeating: 0, count: 4096)
            var from = sockaddr_in()
            var fromLen = socklen_t(MemoryLayout<sockaddr_in>.size)
            let answer = Data("{\"type\":\"wherevercode-platform\",\"version\":1,\"name\":\"WhereverCode-Platform\",\"base_url\":\"http://127.0.0.1:8765\",\"requires_pairing\":true}".utf8)
            while self.running {
                let n = withUnsafeMutablePointer(to: &from) { ptr in
                    ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                        recvfrom(sock, &buffer, buffer.count, 0, $0, &fromLen)
                    }
                }
                guard n > 0 else { continue }
                answer.withUnsafeBytes { buf in
                    withUnsafePointer(to: &from) { ptr in
                        _ = ptr.withMemoryRebound(to: sockaddr.self, capacity: 1) {
                            sendto(sock, buf.baseAddress, answer.count, 0, $0, socklen_t(MemoryLayout<sockaddr_in>.size))
                        }
                    }
                }
            }
        }
        t.start()
        return actual.sin_port.bigEndian
    }

    func stop() {
        running = false
        if fd >= 0 { close(fd); fd = -1 }
    }
}
