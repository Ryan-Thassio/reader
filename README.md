# Lupa Reader

Leitor de PDF e EPUB para Android com **ponteiro de mouse** (estilo touchpad) e **lupa que segue o ponteiro**.

## Como usar
- **Um dedo (modo Ponteiro):** arraste em qualquer lugar da tela para mover o ponteiro; a lupa acompanha. Empurrar o ponteiro contra a borda rola a página.
- **Dois dedos:** rolar a página e fazer pinça para zoom da página.
- **Toque duplo:** liga/desliga a lupa.
- **Botões de volume:** próxima / página anterior.
- **Barra inferior:** ◀ ▶ páginas, toque no número para ir a uma página, interruptor Ponteiro, interruptor Lupa e controle de zoom da lupa (1,5x a 5x).
- **Menu ⋮:** tema (claro, escuro, sépia), estilo da lupa (flutuante ou faixa fixa), tamanho da lupa, sensibilidade do ponteiro, ajustar à largura.
- Com o Ponteiro desligado, um dedo rola a página e deslizar na horizontal troca de página.
- **EPUB:** o livro é paginado pelo app; use o menu para mudar o tamanho da fonte. Imagens e capas são exibidas; estilos CSS do livro são ignorados.
- **Tela inicial:** ao abrir o app aparecem os documentos recentes com capa (primeira página do PDF ou capa do EPUB, quando existir) e o progresso de leitura. Toque para continuar; mantenha pressionado para remover da lista. Voltar na leitura leva à tela inicial.
- **Slider de páginas** na barra inferior para navegar rapidamente.
- **Filtros de tela** (menu ⋮): luz quente (menos luz azul), escurecer, brilho manual e predefinições Noite, Papel e Desligar.
- **Layout do EPUB** (menu ⋮): tamanho da fonte, espaçamento entre linhas e linhas por página (com número fixo, o espaçamento é calculado para preencher a página).
- **Esconder barras** (menu ⋮): oculta a barra superior, a inferior e as barras do sistema para leitura em tela cheia. Um toque simples na tela traz tudo de volta.
- O app lembra o último PDF, a página de cada PDF e suas configurações.

## Compilar pelo GitHub
1. Crie um repositório e envie todo o conteúdo desta pasta (branch `main`).
2. Aba **Actions** > **Build APK** (roda sozinho a cada push, ou use *Run workflow*).
3. Ao terminar, baixe o artefato **LupaReader-debug-apk** e instale o `.apk` no celular.

## Compilar localmente
`gradle assembleDebug` (Gradle 8.9, JDK 17, Android SDK 34).
