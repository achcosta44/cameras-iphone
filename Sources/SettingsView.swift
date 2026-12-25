import SwiftUI

struct SettingsView: View {
    @EnvironmentObject private var model: AppModel
    @Environment(\.dismiss) private var dismiss
    @State private var list: [CameraSettings] = []
    @State private var passwords: [String: String] = [:]
    @State private var email = ""
    @State private var senha = ""
    @State private var aparelhos: [AparelhoNuvem] = []
    @State private var entrando = false
    @State private var resposta: String?

    var body: some View {
        NavigationStack {
            Form {
                conta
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
                        if !aparelhos.isEmpty {
                            Picker("Na nuvem", selection: $camera.nuvemID) {
                                Text("Nenhuma").tag(String?.none)
                                ForEach(aparelhos) { Text($0.nome).tag(String?.some($0.id)) }
                            }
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
            email = ContaNuvem.email
            aparelhos = ContaNuvem.salva?.aparelhos ?? []
            for camera in list { passwords[camera.id] = Keychain.password(for: camera.id) }
        }
    }

    private var conta: some View {
        Section {
            TextField("E-mail", text: $email)
                .keyboardType(.emailAddress)
                .textInputAutocapitalization(.never)
                .autocorrectionDisabled()
            SecureField(aparelhos.isEmpty ? "Senha" : "Senha (já guardada)", text: $senha)
            Button(action: entra) {
                HStack {
                    Text(aparelhos.isEmpty ? "Entrar" : "Entrar de novo")
                    if entrando { Spacer(); ProgressView() }
                }
            }
            .disabled(entrando || email.isEmpty || senha.isEmpty)
            if !aparelhos.isEmpty {
                Button("Sair da conta", role: .destructive) {
                    ContaNuvem.sai()
                    aparelhos = []
                    email = ""
                    for i in list.indices { list[i].nuvemID = nil }
                    resposta = "Toque em Salvar para concluir."
                }
            }
            if let resposta { Text(resposta).font(.footnote) }
        } header: {
            Text("Conta Yoosee (para ver fora de casa)")
        } footer: {
            Text("Use o mesmo e-mail e senha do app Yoosee. Eles ficam guardados só neste iPhone e são enviados apenas à Yoosee.")
        }
    }

    private func entra() {
        entrando = true
        resposta = nil
        Task {
            do {
                let s = try await ContaNuvem.unica.entra(email: email.trimmingCharacters(in: .whitespaces), senha: senha)
                aparelhos = s.aparelhos
                senha = ""
                combina()
                resposta = "Conectado. Confira abaixo se cada câmera está certa e toque em Salvar."
            } catch {
                resposta = (error as? NuvemErro)?.texto ?? "Não consegui entrar"
            }
            entrando = false
        }
    }

    /// Liga cada camera a da conta pelo nome; o que sobrar pode ser escolhido na lista.
    private func combina() {
        func simples(_ s: String) -> String {
            s.folding(options: [.diacriticInsensitive, .caseInsensitive], locale: nil).trimmingCharacters(in: .whitespaces)
        }
        for i in list.indices {
            if let igual = aparelhos.first(where: { simples($0.nome) == simples(list[i].name) }) {
                list[i].nuvemID = igual.id
            } else if !aparelhos.contains(where: { $0.id == list[i].nuvemID }) {
                list[i].nuvemID = nil
            }
        }
    }

    private var cleaned: [CameraSettings] {        list.map {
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
