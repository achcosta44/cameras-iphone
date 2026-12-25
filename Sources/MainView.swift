import SwiftUI

extension Color {
    static let fundo = Color(red: 0.06, green: 0.065, blue: 0.075)
    static let cartao = Color(red: 0.11, green: 0.118, blue: 0.133)
    static let destaque = Color(red: 0.23, green: 0.51, blue: 0.96)
}

struct MainView: View {
    @EnvironmentObject private var model: AppModel

    private let margin: CGFloat = 14
    private let barHeight: CGFloat = 40

    var body: some View {
        GeometryReader { geo in
            let landscape = geo.size.width > geo.size.height
            let mainFrame = mainRect(geo.size, landscape)
            let subFrame = subRect(geo.size, mainFrame)
            let padFrame = padRect(geo.size, subFrame)

            ZStack(alignment: .topLeading) {
                if !landscape {
                    header.frame(width: geo.size.width - margin * 2, height: 44)
                        .offset(x: margin, y: 4)
                }
                ForEach(model.streams) { stream in
                    let isMain = stream.id == model.mainID
                    let frame = isMain ? mainFrame : subFrame
                    CameraCard(stream: stream, isMain: isMain, showBar: !landscape, barHeight: barHeight)
                        .frame(width: frame.width, height: frame.height)
                        .offset(x: frame.minX, y: frame.minY)
                        .opacity(landscape && !isMain ? 0 : 1)
                        .allowsHitTesting(!(landscape && !isMain))
                        .zIndex(isMain ? 0 : 1)
                }
                if !landscape {
                    ControlPad()
                        .frame(width: padFrame.width, height: padFrame.height)
                        .offset(x: padFrame.minX, y: padFrame.minY)
                }
            }
            .animation(.easeInOut(duration: 0.25), value: model.mainID)
        }
        .background(Color.fundo.ignoresSafeArea())
        .sheet(isPresented: $model.showSettings) { SettingsView().environmentObject(model) }
    }

    private var header: some View {
        HStack(spacing: 10) {
            Text("Câmeras").font(.title3.bold())
            Spacer()
            Button(action: model.toggleSound) {
                Image(systemName: model.soundOn ? "speaker.wave.2.fill" : "speaker.slash.fill")
                    .frame(width: 44, height: 38)
                    .background(model.soundOn ? Color.destaque : Color.cartao, in: RoundedRectangle(cornerRadius: 10))
            }
            .accessibilityLabel(model.soundOn ? "Desligar som" : "Ligar som")
            Button { model.showSettings = true } label: {
                Image(systemName: "gearshape.fill")
                    .frame(width: 44, height: 38)
                    .background(Color.cartao, in: RoundedRectangle(cornerRadius: 10))
            }
            .accessibilityLabel("Ajustes")
        }
        .foregroundColor(.white)
    }

    // MARK: Posicoes na tela

    private func mainRect(_ size: CGSize, _ landscape: Bool) -> CGRect {
        if landscape { return CGRect(origin: .zero, size: size) }
        let width = size.width - margin * 2
        return CGRect(x: margin, y: 56, width: width, height: barHeight + width * 9 / 16)
    }

    private func subRect(_ size: CGSize, _ main: CGRect) -> CGRect {
        let width = (size.width - margin * 3) / 2
        return CGRect(x: margin, y: main.maxY + margin, width: width, height: barHeight + width * 9 / 16)
    }

    private func padRect(_ size: CGSize, _ sub: CGRect) -> CGRect {
        CGRect(x: sub.maxX + margin, y: sub.minY, width: sub.width, height: sub.width + 70)
    }
}

/// Liga a tela de video (UIKit) ao SwiftUI.
struct VideoView: UIViewRepresentable {
    let stream: CameraStream
    func makeUIView(context: Context) -> DisplayView { stream.view }
    func updateUIView(_ view: DisplayView, context: Context) {}
}

struct CameraCard: View {
    @EnvironmentObject private var model: AppModel
    @ObservedObject var stream: CameraStream
    let isMain: Bool
    let showBar: Bool
    let barHeight: CGFloat

    var body: some View {
        VStack(spacing: 0) {
            if showBar { bar.frame(height: barHeight) }
            ZStack {
                VideoView(stream: stream)
                overlay
                if isMain { Color.white.opacity(model.flash ? 0.85 : 0).allowsHitTesting(false) }
                if !isMain {
                    Image(systemName: "arrow.left.arrow.right")
                        .font(.caption.bold())
                        .padding(7)
                        .background(.black.opacity(0.55), in: RoundedRectangle(cornerRadius: 7))
                        .padding(6)
                        .frame(maxWidth: .infinity, maxHeight: .infinity, alignment: .bottomTrailing)
                }
            }
            .contentShape(Rectangle())
            .onTapGesture { model.select(stream.id) }
            .accessibilityLabel(isMain ? stream.settings.name : "Destacar \(stream.settings.name)")
        }
        .foregroundColor(.white)
        .background(Color.cartao)
        .clipShape(RoundedRectangle(cornerRadius: showBar ? 12 : 0))
    }

    private var bar: some View {
        HStack(spacing: 7) {
            Circle()
                .fill(stream.status == .live ? Color.green : Color.red.opacity(0.75))
                .frame(width: 9, height: 9)
            Text(stream.settings.name)
                .font(isMain ? .headline : .caption.bold())
                .lineLimit(isMain ? 1 : 2)
                .minimumScaleFactor(0.8)
            if stream.porNuvem {
                Image(systemName: "cloud.fill").font(.caption2).foregroundColor(.gray).accessibilityLabel("Pela nuvem")
            }
            Spacer(minLength: 2)
            if isMain { Text("SD").font(.caption).foregroundColor(stream.hd ? .gray : .white) }
            Toggle("Alta definição", isOn: Binding(get: { stream.hd }, set: { model.setHD($0, for: stream) }))
                .labelsHidden()
                .tint(.destaque)
                .scaleEffect(isMain ? 0.8 : 0.65)
                .frame(width: isMain ? 44 : 34)
            Text("HD").font(.caption).foregroundColor(stream.hd ? .white : .gray)
        }
        .padding(.horizontal, 10)
    }

    @ViewBuilder private var overlay: some View {
        switch stream.status {
        case .live, .stopped:
            EmptyView()
        case .connecting:
            ProgressView().tint(.white)
        case .waiting(let reason):
            VStack(spacing: 6) {
                ProgressView().tint(.white)
                Text("Reconectando: \(reason)").font(.caption2).multilineTextAlignment(.center)
            }
            .padding(6)
            .background(.black.opacity(0.5), in: RoundedRectangle(cornerRadius: 8))
        case .wrongPassword:
            aviso("Confira a senha da câmera")
        case .conta(let texto):
            aviso(texto)
        }
    }

    private func aviso(_ texto: String) -> some View {
            VStack(spacing: 6) {
                Text(texto).font(.caption.bold()).multilineTextAlignment(.center)
                Button("Abrir ajustes") { model.showSettings = true }.font(.caption)
            }
            .padding(8)
            .background(.black.opacity(0.6), in: RoundedRectangle(cornerRadius: 8))
    }
}

/// Controle redondo: setas em volta e foto no centro.
struct ControlPad: View {
    @EnvironmentObject private var model: AppModel

    var body: some View {
        VStack(spacing: 8) {
            Text("Controlando: \(Text(model.main.settings.name).bold().foregroundColor(.white))")
                .font(.caption)
                .foregroundColor(.gray)
                .lineLimit(1)
                .minimumScaleFactor(0.7)
            GeometryReader { geo in
                let size = min(geo.size.width, geo.size.height)
                ZStack {
                    Circle()
                        .fill(RadialGradient(colors: [Color(white: 0.2), Color(white: 0.11)],
                                             center: .top, startRadius: 0, endRadius: size))
                        .overlay(Circle().stroke(Color.white.opacity(0.1)))
                        .shadow(color: .black.opacity(0.5), radius: 10, y: 5)
                    arrow(.up, "chevron.up", "Mover para cima", size).offset(y: -size * 0.345)
                    arrow(.down, "chevron.down", "Mover para baixo", size).offset(y: size * 0.345)
                    arrow(.left, "chevron.left", "Mover para a esquerda", size).offset(x: -size * 0.345)
                    arrow(.right, "chevron.right", "Mover para a direita", size).offset(x: size * 0.345)
                    Button(action: model.takePhoto) {
                        Image(systemName: "camera.fill")
                            .font(.system(size: size * 0.13))
                            .frame(width: size * 0.38, height: size * 0.38)
                            .background(Color(white: 0.26), in: Circle())
                            .overlay(Circle().stroke(Color.white.opacity(0.25), lineWidth: 2))
                    }
                    .accessibilityLabel("Tirar foto")
                }
                .frame(width: size, height: size)
                .position(x: geo.size.width / 2, y: size / 2)
            }
            .aspectRatio(1, contentMode: .fit)
            Text(model.message ?? " ")
                .font(.caption)
                .multilineTextAlignment(.center)
                .lineLimit(2)
        }
        .foregroundColor(.white)
    }

    private func arrow(_ direction: PTZ.Direction, _ icon: String, _ label: String, _ size: CGFloat) -> some View {
        Button { model.move(direction) } label: {
            Image(systemName: icon)
                .font(.system(size: size * 0.11, weight: .bold))
                .frame(width: size * 0.3, height: size * 0.3)
                .contentShape(Circle())
        }
        .opacity(model.moving ? 0.45 : 1)
        .accessibilityLabel(label)
    }
}
