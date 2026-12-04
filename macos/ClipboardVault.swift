import AppKit
import Foundation
import Security
import SwiftUI

struct Clip: Decodable, Identifiable {
    let id: String
    let text: String
    let device: String
    let created: TimeInterval
    let pinned: Bool
}

struct Draft: Encodable {
    let id = UUID()
    let text: String
    let manual: Bool

    enum CodingKeys: String, CodingKey {
        case id, text
    }

    init(text: String, manual: Bool = false) {
        self.text = text
        self.manual = manual
    }
}

struct SendResult: Decodable {
    let merged: Bool?
}

enum VaultError: LocalizedError {
    case address, missingToken, keychain(OSStatus), response(Int), clipboard, denied

    var errorDescription: String? {
        switch self {
        case .address: "请输入 HTTPS 工作区地址。本机调试允许使用 127.0.0.1。"
        case .missingToken: "请输入网页生成的设备令牌。"
        case .keychain(let code): "钥匙串操作失败（\(code)）"
        case .response(401): "设备令牌失效，请重新连接。"
        case .response(let code): "同步请求失败（\(code)）"
        case .clipboard: "剪贴板中没有可同步的纯文本，或文本超过 64 KiB。"
        case .denied: "剪贴板权限已关闭，请在系统设置中允许访问。"
        }
    }
}

enum TokenStore {
    static let query: [String: String] = [
        kSecClass as String: kSecClassGenericPassword as String,
        kSecAttrService as String: "local.clipboard-vault",
        kSecAttrAccount as String: "workspace",
    ]

    static func read() throws -> String? {
        var item: CFTypeRef?
        let options: [String: Any] = query.mapValues { $0 as Any }.merging([kSecReturnData as String: true,
                                     kSecMatchLimit as String: kSecMatchLimitOne] as [String: Any]) { _, new in new }
        let code = SecItemCopyMatching(options as CFDictionary, &item)
        if code == errSecItemNotFound { return nil }
        guard code == errSecSuccess, let data = item as? Data else { throw VaultError.keychain(code) }
        return String(data: data, encoding: .utf8)
    }

    static func save(_ token: String) throws {
        let values = [kSecValueData as String: Data(token.utf8)]
        var code = SecItemUpdate(query as CFDictionary, values as CFDictionary)
        if code == errSecItemNotFound {
            let item = query.mapValues { $0 as Any }.merging(values) { _, new in new }
            code = SecItemAdd(item as CFDictionary, nil)
        }
        guard code == errSecSuccess else { throw VaultError.keychain(code) }
    }

    static func clear() throws {
        let code = SecItemDelete(query as CFDictionary)
        guard code == errSecSuccess || code == errSecItemNotFound else { throw VaultError.keychain(code) }
    }
}

final class NoRedirects: NSObject, URLSessionTaskDelegate {
    func urlSession(
        _ session: URLSession,
        task: URLSessionTask,
        willPerformHTTPRedirection response: HTTPURLResponse,
        newRequest request: URLRequest,
        completionHandler: @escaping (URLRequest?) -> Void
    ) {
        completionHandler(nil)
    }
}

struct Workspace {
    let url: URL
    let token: String

    static let session: URLSession = {
        let config = URLSessionConfiguration.ephemeral
        config.timeoutIntervalForRequest = 8
        config.timeoutIntervalForResource = 12
        return URLSession(configuration: config, delegate: NoRedirects(), delegateQueue: nil)
    }()

    init(address: String, token: String) throws {
        guard let parts = URLComponents(string: address.trimmingCharacters(in: .whitespacesAndNewlines)),
              let url = parts.url, let host = parts.host, !host.isEmpty,
              parts.user == nil, parts.password == nil, parts.query == nil, parts.fragment == nil,
              ["", "/"].contains(parts.path),
              parts.scheme == "https" || (parts.scheme == "http" && host == "127.0.0.1")
        else { throw VaultError.address }
        let token = token.trimmingCharacters(in: .whitespacesAndNewlines)
        guard !token.isEmpty else { throw VaultError.missingToken }
        self.url = url
        self.token = token
    }

    func request(_ draft: Draft? = nil) async throws -> Data {
        var request = URLRequest(url: url.appending(path: "api/clips"))
        request.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
        if let draft {
            request.httpMethod = "POST"
            request.setValue("application/json", forHTTPHeaderField: "Content-Type")
            request.httpBody = try JSONEncoder().encode(draft)
        }
        let (data, response) = try await Self.session.data(for: request)
        let code = (response as? HTTPURLResponse)?.statusCode ?? 0
        guard (200..<300).contains(code) else { throw VaultError.response(code) }
        return data
    }

    func list() async throws -> [Clip] {
        try await JSONDecoder().decode([Clip].self, from: request())
    }

    func send(_ draft: Draft) async throws -> SendResult {
        try await JSONDecoder().decode(SendResult.self, from: request(draft))
    }
}

@MainActor
final class ClipboardModel: ObservableObject {
    @Published var address = UserDefaults.standard.string(forKey: "address") ?? ""
    @Published var tokenInput = ""
    @Published var status = "输入工作区地址和设备令牌"
    @Published private(set) var connected = false
    @Published private(set) var clips: [Clip] = []
    @Published private(set) var pending: [Draft] = []
    @Published var autoSend = false {
        didSet { seenChange = board.changeCount }
    }

    private var workspace: Workspace?
    private var generation = UUID()
    private var syncing = false
    private var connecting = false
    private let board = NSPasteboard.general
    private var seenChange = 0
    private var lastRequest = Date.distantPast
    private var feedbackUntil = Date.distantPast
    private static let ignoredTypes: Set<String> = [
        "org.nspasteboard.TransientType", "org.nspasteboard.ConcealedType",
        "org.nspasteboard.AutoGeneratedType", "com.agilebits.onepassword",
        "com.apple.is-remote-clipboard", "public.file-url",
    ]

    init() {
        seenChange = board.changeCount
        do {
            if !address.isEmpty, let token = try TokenStore.read() {
                workspace = try Workspace(address: address, token: token)
                connected = true
                status = "正在连接"
            }
        } catch {
            status = error.localizedDescription
        }
        Task { [weak self] in
            while !Task.isCancelled {
                try? await Task.sleep(for: .milliseconds(450))
                guard let self else { return }
                self.tick()
            }
        }
    }

    func connect() async {
        guard !connecting else { return }
        connecting = true
        defer { connecting = false }
        let newAddress = address
        do {
            let candidate = try Workspace(address: newAddress, token: tokenInput)
            let history = try await candidate.list()
            try TokenStore.save(candidate.token)
            UserDefaults.standard.set(candidate.url.absoluteString, forKey: "address")
            generation = UUID()
            autoSend = false
            pending = []
            clips = history
            workspace = candidate
            connected = true
            tokenInput = ""
            status = "已连接"
        } catch {
            status = error.localizedDescription
        }
    }

    func disconnect() {
        guard !connecting else { return }
        do {
            try TokenStore.clear()
            generation = UUID()
            UserDefaults.standard.removeObject(forKey: "address")
            autoSend = false
            pending = []
            clips = []
            workspace = nil
            connected = false
            status = "已断开"
        } catch {
            status = error.localizedDescription
        }
    }

    private func capture() throws -> String {
        if #available(macOS 26.0, *), board.accessBehavior == .alwaysDeny {
            throw VaultError.denied
        }
        let types = (board.types ?? []).map(\.rawValue)
        guard Self.ignoredTypes.isDisjoint(with: types),
              let text = board.string(forType: .string),
              !text.trimmingCharacters(in: .whitespacesAndNewlines).isEmpty,
              text.utf8.count <= 64 * 1024 else { throw VaultError.clipboard }
        return text
    }

    func sendCurrent() {
        guard connected else { return }
        guard pending.count < 100 else {
            status = "待上传队列已满，请先恢复网络。"
            return
        }
        do {
            let text = try capture()
            seenChange = board.changeCount
            pending.append(Draft(text: text, manual: true))
            synchronize()
        } catch {
            status = error.localizedDescription
        }
    }

    func restore(_ clip: Clip) {
        board.clearContents()
        let written = board.setString(clip.text, forType: .string)
        seenChange = board.changeCount
        status = written ? "已复制到本机" : "写入本机剪贴板失败"
        feedbackUntil = Date().addingTimeInterval(5)
    }

    private func tick() {
        if connected && autoSend && board.changeCount != seenChange {
            seenChange = board.changeCount
            if pending.count < 100, let text = try? capture() {
                pending.append(Draft(text: text))
            }
        }
        if Date().timeIntervalSince(lastRequest) >= 4 { synchronize() }
    }

    func synchronize() {
        guard let workspace, !syncing else { return }
        syncing = true
        lastRequest = Date()
        let currentGeneration = generation
        Task {
            defer { syncing = false }
            do {
                for draft in pending {
                    let result = try await workspace.send(draft)
                    guard generation == currentGeneration else { return }
                    pending.removeAll { $0.id == draft.id }
                    if draft.manual {
                        status = result.merged == true ? "已存在，已移到顶部" : "已发送"
                        feedbackUntil = Date().addingTimeInterval(5)
                    }
                }
                let history = try await workspace.list()
                guard generation == currentGeneration else { return }
                clips = history
                if Date() >= feedbackUntil {
                    status = pending.isEmpty ? "已同步" : "等待发送 \(pending.count) 条"
                }
            } catch {
                guard generation == currentGeneration else { return }
                status = error.localizedDescription
                status += pending.isEmpty ? "" : " · 待发送 \(pending.count) 条"
            }
        }
    }
}

struct VaultView: View {
    @ObservedObject var model: ClipboardModel
    @State private var filter = ""
    @State private var settings = false

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("剪贴匣").font(.title2.bold())
                Spacer()
                Button("连接设置", systemImage: "gearshape") { settings.toggle() }
                    .labelStyle(.iconOnly)
                    .help("连接设置")
            }
            if !model.connected || settings {
                TextField("工作区地址", text: $model.address)
                SecureField("设备令牌", text: $model.tokenInput)
                HStack {
                    Button("连接") { Task { await model.connect() } }
                    if model.connected {
                        Button("断开") { model.disconnect() }
                    }
                }
            }
            if model.connected {
                HStack {
                    Button("发送当前剪贴板") { model.sendCurrent() }
                    Button("刷新") { model.synchronize() }
                }
                Toggle("自动上传复制的文字", isOn: $model.autoSend)
                TextField("搜索历史", text: $filter)
                let entries = model.clips.filter {
                    filter.isEmpty || $0.text.localizedCaseInsensitiveContains(filter)
                        || $0.device.localizedCaseInsensitiveContains(filter)
                }
                List(entries) { clip in
                    Button {
                        model.restore(clip)
                    } label: {
                        VStack(alignment: .leading, spacing: 3) {
                            Text(clip.text).lineLimit(2)
                            Text(clip.device).font(.caption).foregroundStyle(.secondary)
                        }.frame(maxWidth: .infinity, alignment: .leading)
                    }.buttonStyle(.plain).help("复制到本机")
                }
                .frame(height: 225)
            }
            HStack {
                Text(model.status).font(.caption).foregroundStyle(.secondary)
                Spacer()
                Button("退出") { NSApp.terminate(nil) }
            }
        }
        .padding(16)
        .frame(width: 390)
    }
}

@main
struct ClipboardVaultApp: App {
    @StateObject private var model = ClipboardModel()

    var body: some Scene {
        MenuBarExtra("剪贴匣", systemImage: "clipboard") {
            VaultView(model: model)
        }.menuBarExtraStyle(.window)
    }
}
