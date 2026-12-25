import Foundation
import Security

struct CameraSettings: Codable, Identifiable, Equatable {
    var id: String
    var name: String
    var host: String
    var user: String
    /// Ligado para cameras que recusam a senha no formato padrao, mas liberam o video sem ela.
    var withoutPassword: Bool
    /// Identificacao na conta Yoosee, usada fora de casa.
    var nuvemID: String?

    static let defaults = [
        CameraSettings(id: "cam1", name: "Portão", host: "192.168.3.47", user: "admin", withoutPassword: false),
        CameraSettings(id: "cam2", name: "Porta da Rua", host: "192.168.3.56", user: "admin", withoutPassword: true)
    ]

    private static let key = "cameras"

    static func load() -> [CameraSettings] {
        guard let data = UserDefaults.standard.data(forKey: key),
              let saved = try? JSONDecoder().decode([CameraSettings].self, from: data),
              saved.count == defaults.count else { return defaults }
        return saved
    }

    static func save(_ list: [CameraSettings]) {
        if let data = try? JSONEncoder().encode(list) { UserDefaults.standard.set(data, forKey: key) }
    }
}

/// Senhas ficam no cofre do iPhone (Keychain), nunca no codigo nem em arquivo.
enum Keychain {
    private static func query(_ id: String) -> [CFString: Any] {
        [kSecClass: kSecClassGenericPassword, kSecAttrService: "cameras-da-casa", kSecAttrAccount: id]
    }

    static func password(for id: String) -> String {
        var q = query(id)
        q[kSecReturnData] = true
        q[kSecMatchLimit] = kSecMatchLimitOne
        var result: CFTypeRef?
        guard SecItemCopyMatching(q as CFDictionary, &result) == errSecSuccess,
              let data = result as? Data else { return "" }
        return String(decoding: data, as: UTF8.self)
    }

    static func set(_ password: String, for id: String) {
        SecItemDelete(query(id) as CFDictionary)
        guard !password.isEmpty else { return }
        var q = query(id)
        q[kSecValueData] = Data(password.utf8)
        q[kSecAttrAccessible] = kSecAttrAccessibleWhenUnlockedThisDeviceOnly
        SecItemAdd(q as CFDictionary, nil)
    }
}
