# Estúdio Mágico 🎙️

Gravador de voz com limpeza de ruído estilo estúdio, **100% offline e sem IA**:
nada sai do celular, não precisa de internet, conta ou assinatura.

Feito e otimizado para o **Samsung Galaxy M55** (funciona do Android 8 em diante).

## Como usar

1. Toque no botão de gravar e fique **2 segundos em silêncio** — o app aprende
   o ruído do ambiente (ventilador, chiado, rua).
2. Fale normalmente, a uns **15–20 cm** do celular, sem cobrir os microfones.
3. Toque de novo para parar. O app limpa sozinho e mostra o resultado.
4. Compare **▶ Original** e **▶ Limpo**, ajuste a força da limpeza
   (Leve/Média/Forte — ele refaz a limpeza na hora), compartilhe ou salve
   na pasta `Música/EstudioMagico`.

Gravações de até 5 minutos nesta versão. O original nunca é apagado.

## Modos de captura

- **Qualidade máxima** (padrão): grava com a fonte de reconhecimento de voz e
  liga também o redutor de ruído do próprio Galaxy, somando com a nossa limpeza.
- **Voz pura**: grava sem processamento do aparelho (fonte UNPROCESSED quando
  disponível) e deixa só a nossa limpeza trabalhar. Bom para comparar.

## A limpeza (DSP clássico, sem IA)

1. Filtro passa-alta de 75 Hz (tira vibração e "bufo");
2. Redução de ruído espectral (STFT): perfil do ruído aprendido da calibração
   inicial e dos trechos mais quietos, subtraído frequência por frequência,
   com suavização para não dar aquele som "debaixo d'água";
3. Equalização de voz: presença em 3,2 kHz e brilho em 8 kHz;
4. Compressor 3:1 + limitador macio com teto de −1 dB;
5. Normalização de volume para padrão de podcast/vídeo;
6. Corte automático do silêncio do começo (calibração) e do fim.

Gravação em **WAV 48 kHz mono** (sem compressão que estrague a qualidade).
A tela mostra uma estimativa de quantos dB o ruído de fundo caiu.

Limites honestos: ruído constante (ventilador, chiado, trânsito ao fundo)
some muito bem; outra pessoa falando junto, TV ligada ou eco forte de sala
vazia diminuem, mas não desaparecem. Gravação estourada também não tem conserto
— por isso falar perto e sem gritar importa mais que qualquer efeito.

## Estrutura

- `src/br/com/meuid/estudiomagico/MainActivity.java` — tela e gravação.
- `src/br/com/meuid/estudiomagico/StudioCleaner.java` — motor de limpeza em
  Java puro (dá para testar fora do celular:
  `java StudioCleaner entrada.wav saida.wav [0|1|2]`).
- `src/br/com/meuid/estudiomagico/ShareProvider.java` — compartilhamento do WAV.
- `build.sh` — compila o APK sem Gradle (aapt2 + javac + d8 + zipalign + apksigner).

## Compilar

```bash
export ANDROID_HOME=/caminho/do/android-sdk
./build.sh
```

Gera `estudio-magico-1.1.apk`. A chave de assinatura (`debug.keystore`) fica
fora do ZIP do projeto e deve ser reusada nas próximas versões para o
aplicativo atualizar por cima.

## Versão

- **1.1** — visual sóbrio e minimalista de terminal (fundo preto puro,
  fonte monoespaçada, verde fósforo, comandos e barra de progresso em texto),
  a pedido do Meuid depois de aprovar o funcionamento da 1.0 no M55.
  Nenhuma mudança na gravação ou na limpeza.
- **1.0** — primeira versão para o Galaxy M55: gravação WAV 48 kHz com
  calibração de ruído de 2 s, limpeza automática sem IA, antes/depois,
  força da limpeza ajustável, compartilhar e salvar em Música.
