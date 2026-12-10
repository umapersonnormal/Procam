# Ultra Camera Pro 8K

Aplicativo de câmera profissional para Android (Kotlin + Camera2). Foi otimizado para o
Samsung Galaxy S24 FE e funciona em qualquer aparelho com Android 10 (API 29) ou superior.

- **Pacote:** `com.ultracamera.pro`. Versão 1.0.1 (versionCode 2).
- **minSdk 29 / targetSdk 35.** Pronto para AAB (`./gradlew :app:bundleRelease`).
- **Módulos:**
  - `app`: interface, Camera2, armazenamento.
  - `imaging`: motor de processamento de imagem em Kotlin puro, testável na JVM.

---

## 1. Instalação do APK

1. Copie `app-release.apk` para o celular, ou baixe-o diretamente nele.
2. Abra o arquivo. Se o Android pedir, permita **"Instalar apps desconhecidos"** para o app usado
   para abrir o arquivo (Arquivos, Chrome, etc.).
3. Toque em **Instalar** e depois abra **Ultra Camera Pro 8K**.
4. Conceda a permissão de **Câmera**. A permissão de **Fotos** é opcional: serve só para a galeria
   listar fotos do app criadas antes de uma reinstalação.
5. Abra **Configurações → Relatório de hardware** para ver exatamente o que o seu aparelho expõe
   (8K nativo ou não, RAW, controles manuais, lentes).

Pela linha de comando: `adb install -r app-release.apk`.

> O APK distribuído é assinado com uma chave de desenvolvimento. Ele instala normalmente, mas
> para publicar na Play Store gere a sua própria chave (seção 3). Uma build assinada com outra
> chave não atualiza esta instalação: é preciso desinstalar antes.

## 2. Compilar o projeto

Requisitos: Android Studio Ladybug ou mais novo (ou JDK 17+) e Android SDK 35.

```bash
./gradlew :imaging:test          # testes do motor de imagem (JVM)
./gradlew :app:assembleDebug     # APK de depuração (id com sufixo .debug)
./gradlew :app:assembleRelease   # APK de release (R8 + shrink de recursos)
./gradlew :app:bundleRelease     # AAB para a Play Store
```

No Android Studio: **File → Open** e selecione a pasta do projeto.

## 3. Publicação na Play Store (AAB)

1. Gere a chave de upload. Veja `keystore.properties.example`.
2. Copie `keystore.properties.example` para `keystore.properties` e preencha os dados. Esse
   arquivo e a pasta `keystore/` estão no `.gitignore`.
3. Rode `./gradlew :app:bundleRelease` e envie `app/build/outputs/bundle/release/app-release.aab`.
4. A Play Store gera APKs por ABI automaticamente.
5. **Segurança dos dados:** o app não coleta dados próprios. As bibliotecas do ML Kit podem enviar
   métricas anônimas de uso da própria biblioteca (veja o arquivo de licenças).

O workflow `.github/workflows/android.yml` roda os testes e o lint e gera o APK e o AAB em cada push.

---

## 4. Recursos implementados

Legenda de validação:
- **[T]**: algoritmo coberto por teste automatizado, que passa (veja a seção 6).
- **[C]**: implementado e compilado, mas **não executado em um aparelho real** (veja a seção 6).

### Captura (Camera2)
- [C] Consulta real das capacidades por lente: tamanhos JPEG/YUV/RAW/HEIC, modo de resolução
  máxima do sensor (`SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION`), faixas de ISO e exposição, foco,
  zoom, OIS e flash. Nada é presumido.
- [C] **8K (7680×4320) como padrão.** É nativo apenas quando algum stream do sensor cobre
  7680×4320 em 16:9 sem ampliação. Nesse caso, o app recorta e reduz.
- [C] Sem 8K nativo, o app usa a maior resolução nativa e **avisa na tela**.
- [C] **SR 8K** é uma opção separada (modo e resolução): super-resolução multiquadro. O arquivo
  recebe o sufixo `_SR8K` e a descrição EXIF "SUPER-RESOLUTION (UPSCALED, NOT A NATIVE CAPTURE)".
  A galeria e o visualizador mostram o selo "ampliada".
- [C] Seleção de lentes:
  - lentes físicas pela razão de zoom da câmera lógica (como a Samsung expõe as lentes);
  - câmeras traseiras que abrem separadamente;
  - câmera frontal.
- [C] Zoom óptico/digital por pinça, slider logarítmico e botões de lente.
- [C] Toque para AF/AE, toque longo para travar AE/AF, toque duplo para liberar.
- [C] Sessões com reconfiguração e listas de fallback (`isSessionConfigurationSupported`).
  Reconexão automática após erro da câmera.

### Controles manuais (modo Pro / Pro RAW / Astro / Movimento)
- [C] ISO, velocidade do obturador e EV.
- [C] Foco manual (em dioptrias), AF-S, AF-C e macro.
- [C] Balanço de branco por **Kelvin** (2000–10000 K) e predefinições. Os ganhos são calculados a
  partir das matrizes de calibração do sensor. [T] Conversão Kelvin↔ganhos.
- [C] Medição matricial, central e pontual.
- [C] Prévia com exposição manual real até 1/15 s. Exposições mais longas são simuladas na prévia
  por compensação de ISO; a foto usa o valor real.
- [C] Histograma RGB/luma ao vivo, zebra de superexposição (limiar ajustável), focus peaking,
  grade (terços, áurea, quadrada, diagonal), nível eletrônico, temporizador (3/5/10 s), flash,
  lanterna, disparo pelos botões de volume, som e vibração.

### Modos (15)
- [C] Os 15 modos:

  | Modo | Funcionamento |
  | --- | --- |
  | Auto | Decide entre noite, HDR e multiquadro |
  | Pro | Controles manuais |
  | Pro RAW | DNG, com empilhamento RAW opcional |
  | HDR | Bracketing de 3 ou 5 exposições |
  | Noite | Empilhamento de quadros |
  | Retrato | Segmentação de pessoa e desfoque de fundo |
  | Paisagem | Multiquadro e realce de paisagem |
  | Macro | Lente de foco mais próximo |
  | Panorama | Cilíndrico, guiado por giroscópio |
  | Longa exposição | Média ou rastros de luz |
  | Astro | Tripé, foco no infinito, exposições longas |
  | Movimento | Obturador rápido e rajada |
  | Alta resolução | Resolução máxima do sensor |
  | SR 8K | Super-resolução multiquadro |
  | Sequência | Rajada ou intervalômetro |

### Fotografia computacional (módulo `imaging`)
- [T] Alinhamento piramidal por blocos com refinamento subpixel (Lucas-Kanade). Erro de ≤ 0,03 px
  em teste.
- [T] Fusão robusta de rajada (redução de ruído multiquadro) com rejeição de objetos em movimento.
  - Teste: PSNR de 30,1 dB → 37,2 dB.
  - Fantasma residual 3,0.
- [T] Super-resolução multiquadro (kernels de reconstrução).
  - Teste: 31,06 dB.
  - Contra 29,35 dB do Lanczos de quadro único.
- [T] HDR por fusão de exposições (Mertens) com anti-fantasma. Teste: 12,1% → 0% de pixels
  estourados.
- [T] Modo noite: empilhamento + mapeamento de tons local. Teste: brilho médio 34 → 92, com
  redução de ruído.
- [T] Panorama cilíndrico com registro, compensação de ganho e mesclagem.
- [T] Empilhamento RAW em Bayer com modelo de ruído. Teste: RMSE 20,0 → 10,2.
- [T] Lanczos-3, rotações, perfis de cor e bokeh por máscara.
- [C] Aprimoramento por cena:
  - O ML Kit classifica a cena no aparelho.
  - O app ajusta ruído, nitidez e saturação por região (céu, vegetação, pele).
  - Fica **desligado por padrão**. Liga-se no chip "IA" ou nas Configurações.
  - **Não adiciona nem remove conteúdo.**
- [C] Retrato: máscara de pessoa (ML Kit Selfie Segmentation) e desfoque de fundo.

### Formatos e metadados
- [C] JPEG (qualidade configurável), JPEG 100, PNG, HEIF (HEIC do ISP ou codificador HEVC; se não
  houver, salva em JPEG e avisa), DNG e DNG+JPEG.
- [C] EXIF completo: exposição, ISO, abertura, focal, focal equivalente, flash, WB, data,
  fabricante, modelo, lente, software e descrição do processamento. Orientação correta conforme
  a posição do aparelho e espelhamento opcional da frontal.

### Galeria
- [C] Grade com filtro por pasta (modo ou mês).
- [C] Visualizador com zoom por pinça e toque duplo (1:1).
- [C] **Antes/Depois** com divisória arrastável. Usa o quadro original guardado de forma privada,
  com limite de 1,5 GB.
- [C] Informações EXIF, compartilhar e excluir (com confirmação do sistema quando necessário).
- [C] Exportar em JPEG 100, PNG ou HEIF.
- [C] **Ampliar para 8K**: interpolação rotulada `_UPSCALED8K`, precedida de um aviso de que não é
  captura nativa.
- [C] "Salvar cópia em…" (qualquer pasta).

### Armazenamento, desempenho e confiabilidade
- [C] Salva em `DCIM/UltraCameraPro/<modo ou mês>` via MediaStore (`IS_PENDING`) ou numa pasta
  escolhida pelo usuário (SAF, permissão persistente).
- [C] Processamento em segundo plano em fila única. A captura não bloqueia a interface.
- [C] Controle de memória antes de aceitar novas fotos.
- [C] **Sem perda de fotos:** o quadro de referência é gravado antes do processamento. Se o app for
  encerrado no meio, a foto é recuperada e publicada na próxima abertura.
- [C] Se o processamento falhar, a foto de referência é publicada mesmo assim.
- [C] Gerenciamento térmico (`PowerManager`): reduz quadros e threads quando o aparelho aquece.
  Em temperatura crítica, desativa modos pesados.
- [C] Perfis de imagem: Natural, Vívido, Profissional, Cinematográfico e Neutro.

---

## 5. Limitações reais de hardware

1. **8K nativo depende do que o fabricante expõe a apps de terceiros.**
   - O sensor principal do S24 FE tem 50 MP (≈8160×6120). O recorte 16:9 é 8160×4590 e cobre o
     8K. Isso só é possível se o Camera2 entregar a resolução cheia a apps de terceiros: no stream
     padrão ou no modo `MAXIMUM_RESOLUTION`.
   - Vários Galaxy entregam só 12 MP (4000×3000, pixel binning) a apps de terceiros. Nesse caso
     **não existe 8K nativo**. O app usa a maior resolução nativa e oferece apenas o **SR 8K**,
     rotulado como ampliado.
   - O Relatório de hardware mostra "8K nativo: SIM/NÃO" para o seu aparelho.
2. **Lentes secundárias (ultra-wide e tele 3x):** a Samsung normalmente as expõe só pela razão de
   zoom da câmera lógica. O ISP escolhe a lente física e pode usar recorte digital da principal em
   pouca luz. O app não tem como forçar a lente física nesses casos.
3. **RAW e controles manuais** só existem nas lentes que declaram `RAW` e `MANUAL_SENSOR`.
   - Lentes sem essas capacidades ocultam os formatos DNG.
   - Nelas, o app avisa "sem controle manual".
4. **Exposição máxima** é limitada por `SENSOR_INFO_EXPOSURE_TIME_RANGE`, frequentemente cerca de
   0,5 a 1 s em apps de terceiros. Exposições mais longas (Astro e Longa exposição) são obtidas por
   empilhamento de vários quadros.
5. **Rajada em resolução máxima** é lenta (stall do modo de resolução máxima). Os modos
   multiquadro usam o stream YUV de até cerca de 16 MP.
6. **Super-resolução:** em cenas sem movimento de mão, os quadros são quase idênticos e o ganho de
   detalhe é pequeno. O resultado é sempre rotulado como ampliado.
7. **HEIF** depende de um codificador HEVC capaz do tamanho pedido. Se não houver, o app salva em
   JPEG e avisa.
8. **Uso de memória:** imagens de 50 MP exigem bastante RAM. Por isso o app usa `largeHeap`,
   processa uma foto por vez e recusa novas capturas quando a memória está no limite.

## 6. O que foi validado e o que não foi

**Validado neste ambiente:**
- `./gradlew :imaging:test`: 10 testes de algoritmo, todos passam, com os números acima. As cenas
  são sintéticas, com ruído, deslocamentos subpixel, objetos em movimento e altas luzes.
- Testes de interface em Android simulado (Robolectric, Android 14 e 15), em
  `app/src/test`:
  - todas as telas abrem e fecham sem erro: câmera (com e sem permissão), galeria,
    configurações, licenças e relatório de hardware;
  - com câmeras simuladas no formato do S24 FE (câmera lógica traseira com zoom, streams de
    12 MP, frontal), o app abre a câmera, cria a sessão, percorre os 15 modos, alterna para a
    frontal e volta, usa os botões da barra superior e pausa/retoma sem fechar.
  - Para rodar: `./gradlew :app:testDebugUnitTest`.
- Compilação completa do app (debug e release com R8).
- Lint: **0 erros**.
- AAB gerado.
- APK verificado com `apksigner` e `aapt2`.

**Não validado:**
- O ambiente de desenvolvimento não tem um aparelho Android nem aceleração de hardware para
  emulador. A simulação não entrega imagens reais do sensor, então **a captura e o
  processamento de fotos não foram executados num aparelho real**: abertura da
  câmera, captura, controles manuais, salvamento, galeria e desempenho no S24 FE.
- Esses recursos estão marcados **[C]**: implementados e compilados, mas aguardando teste no
  aparelho.
- Recomenda-se este roteiro de teste:
  1. Abrir o Relatório de hardware.
  2. Testar cada modo.
  3. Testar os formatos JPEG, HEIF e DNG.
  4. Testar o Antes/Depois e a exportação.
  5. Forçar o encerramento do app durante o processamento de uma foto noturna e verificar a
     recuperação.

## 7. Licenças

A lista completa de bibliotecas, autores, licenças, links e atribuições científicas está em
`app/src/main/assets/THIRD_PARTY_LICENSES.txt`. No app, ela fica em **Configurações → Licenças e
atribuições**. Todas as dependências são compatíveis com distribuição na Google Play: Apache 2.0
e os Termos do ML Kit.

## Histórico

- **1.0.1:** corrige o fechamento imediato ao abrir o app (os botões da barra superior não
  tinham largura/altura definidas, e o Android abortava ao montar a tela). Adiciona testes de
  interface em Android simulado. Leitura das câmeras físicas tolerante a falhas.
- **1.0.0:** versão inicial.
