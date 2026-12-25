import SwiftUI

struct SettingsView: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var list: [CameraSettings] = []
    @State private var passwords: [String: String] = [:]

    var body: some View {
        NavigationStack {
            Form {
                ForEach($list) { $camera in
                    Section {
                        TextField("Nome", text: $camera.name)
                        TextField("Endereço IP", text: $camera.host)
                            .keyboardType(.decimalPad)
                            .autocorrectionDisabled()
                        Toggle("Abrir sem senha", isOn: $camera.withoutPassword)
                        if !camera.withoutPassword {
                            SecureField("Senha da câmera", text: password(camera.id))
                        }
                    } header: {
                        Text(camera.name)
                    } footer: {
                        if camera.withoutPassword {
                            Text("Para a câmera que recusa a senha, mas libera o vídeo na rede da casa.")
                        } else {
                            Text("É a senha definida no app Yoosee. Ela fica guardada só neste iPhone.")
                        }
                    }
                }
            }
            .navigationTitle("Ajustes")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar {
                ToolbarItem(placement: .cancellationAction) { Button("Cancelar") { dismiss() } }
                ToolbarItem(placement: .confirmationAction) {
                    Button("Salvar") { model.saveSettings(cleaned, passwords: passwords) }
                }
            }
        }
        .onAppear {
            guard list.isEmpty else { return }
            list = model.streams.map { $0.settings }
            for camera in list { passwords[camera.id] = Keychain.password(for: camera.id) }
        }
    }

    private var cleaned: [CameraSettings] {
        list.map {
            var camera = $0
            // o teclado em portugues pode colocar virgula no lugar do ponto
            camera.host = camera.host.replacingOccurrences(of: ",", with: ".").trimmingCharacters(in: .whitespaces)
            return camera
        }
    }

    private func password(_ id: String) -> Binding<String> {
        Binding(get: { passwords[id] ?? "" }, set: { passwords[id] = $0 })
    }
}
