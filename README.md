# Câmeras

App de iPhone para ver câmeras Yoosee sem computador ligado: em casa, direto pelo Wi-Fi; fora de casa, pela nuvem da Yoosee.

- Uma câmera em destaque (HD) e outra menor (SD); toque na menor para trocar.
- Som da câmera em destaque, setas para girar e foto direto na galeria.
- As senhas são digitadas no app e ficam no cofre (Keychain) do iPhone. Não há senha no código.
- O acesso pela nuvem não é oficial e pode parar se a Yoosee mudar o serviço. Créditos em `LICENCAS.md`.

O GitHub Actions monta o arquivo `Cameras.ipa` a cada alteração; ele aparece em **Releases**.

## Android

A pasta `android` tem o mesmo app para Android 8 ou mais novo, sempre pela nuvem da Yoosee. Baixe o `Cameras.apk` em **Releases > Câmeras para Android**. As senhas ficam cifradas no celular, com a chave guardada no Android Keystore.

## Computador

A pasta `pc` tem o mesmo app para Windows. O GitHub Actions monta o `Cameras.jar`, que roda no Java 8 ou mais novo e abre em uma janela do Chrome ou do Edge. A conta fica cifrada com a proteção do próprio Windows. Só atende o próprio computador.
