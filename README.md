# Gravador de Tutoriais (Android)

App simples para gravar tudo o que fazes no ecrã do telemóvel, com a tua narração
pelo microfone, para criar vídeos tutoriais para os alunos.

## O que faz

- Grava o ecrã inteiro (ou só uma app, no Android 14+) em **MP4 H.264**, 30 fps.
- Grava a **tua voz pelo microfone** (AAC, mono), que pode ser desligada.
- Qualidade **720p**, **1080p** (recomendado) ou **nativa**. Se o telemóvel não suportar
  a resolução escolhida, a app baixa-a automaticamente até uma que funcione.
- **Contagem decrescente de 3 s** e pequena vibração quando a gravação começa.
- **Pausa / Retomar / Parar** na notificação (com cronómetro).
- Guarda em **Filmes/Tutoriais** (aparece na Galeria) e mostra uma notificação para abrir o vídeo.
- Atalho para ativar **«Mostrar toques»**, para os alunos verem onde tocas.
- Sem bibliotecas externas: só APIs do Android (MediaProjection + MediaRecorder).
- Funciona do Android 8.0 ao Android 15.

## Como compilar e instalar

1. Instala o **Android Studio** (versão recente, Ladybug ou mais nova).
2. `File > Open…` e escolhe a pasta `GravadorTutoriais`. Espera que o Gradle sincronize
   (descarrega o SDK 35 e o plugin Android na primeira vez).
3. No telemóvel: ativa as **Opções de programador** (toca 7× em «Número de compilação»)
   e depois a **Depuração USB**.
4. Liga o telemóvel por USB e carrega em **Run ▶**.

Para gerar um APK para partilhar: `Build > Build App Bundle(s) / APK(s) > Build APK(s)`.
O ficheiro fica em `app/build/outputs/apk/debug/app-debug.apk`.

Pela linha de comandos (com o Android SDK instalado e `ANDROID_HOME` definido):

```bash
./gradlew assembleDebug
adb install -r app/build/outputs/apk/debug/app-debug.apk
```

## Como usar

1. Abre a app, escolhe a qualidade e se queres narração.
2. Carrega em **Iniciar gravação** e aceita o pedido do Android para captar o ecrã.
3. A app sai do ecrã sozinha; ao fim da contagem o telemóvel vibra e começa a gravar.
4. Para pausar ou parar, puxa a barra de notificações.

## Limitações conhecidas

- **Som interno** (o som das apps/vídeos que mostras) não é gravado: só o microfone.
  Dá para acrescentar no Android 10+ (AudioPlaybackCapture + MediaCodec), mas exige
  um motor de gravação diferente.
- Quando paras pela barra de notificações, os últimos segundos mostram essa barra:
  corta-os na edição.
- Apps protegidas (bancos, streaming) aparecem a preto, por regra do Android.
- Se rodares o ecrã durante a gravação, o vídeo mantém o tamanho inicial e
  a imagem rodada aparece com barras pretas.

## Estrutura

```
app/src/main/
├── AndroidManifest.xml          permissões e serviço (mediaProjection|microphone)
├── java/pt/sinergias/gravadortutoriais/
│   ├── MainActivity.kt          ecrã principal, permissões, pedido de captura
│   ├── RecorderService.kt       serviço de gravação (MediaProjection + MediaRecorder)
│   └── RecorderState.kt         estado partilhado entre ecrã e serviço
└── res/                         layout, textos em português, ícones
```
