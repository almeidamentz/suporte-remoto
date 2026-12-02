# Suporte Remoto: guia de instalação

Uma ferramenta própria para **ver a tela do celular Android** de um colaborador.
Você gera um link no painel e manda por WhatsApp. A pessoa toca em **Iniciar suporte** e a tela dela aparece no seu computador.

Por enquanto é só visualização: você vê a tela e orienta por telefone ou WhatsApp, mas não controla o celular. No iPhone a Apple não permite esse tipo de app, então a página do link já ensina a pessoa a compartilhar a tela por chamada de vídeo no WhatsApp.

## O que tem aqui

| Pasta / arquivo | O que é |
|---|---|
| `server/` | O servidor: painel do técnico, página do link e retransmissão da tela |
| `android/` | O código do aplicativo Android |
| `.github/workflows/gerar-apk.yml` | Faz o GitHub compilar o app sozinho e publicar o arquivo `.apk` |
| `render.yaml` | Configuração para hospedar o servidor de graça no Render |

> A pasta **CHAVE-DO-APP-NAO-ENVIAR** vem separada. Ela tem a "assinatura" do seu app. Guarde em local seguro e **nunca** envie ao GitHub.

---

## Passo a passo (cerca de 30 minutos, tudo gratuito)

Você vai precisar de duas contas gratuitas: **GitHub**, que guarda o código e compila o app, e **Render**, que mantém o servidor no ar.

### 1. Colocar o projeto no GitHub

1. Crie uma conta em **github.com**.
2. Clique em **+ → New repository**.
   - Nome: `suporte-remoto`
   - Marque **Public**. O código não contém senhas, e o repositório precisa ser público para os celulares conseguirem baixar o app.
   - Clique em **Create repository**.
3. Na página do repositório, clique em **uploading an existing file**.
4. Arraste **todo o conteúdo** da pasta `suporte-remoto` (as pastas `server`, `android`, `.github` e os arquivos soltos) e clique em **Commit changes**.
   - ⚠️ A pasta `.github` começa com ponto e pode ficar oculta. No Windows: Explorer → Exibir → Itens ocultos. No Mac: no Finder, `Cmd + Shift + .`. Confira se ela aparece no GitHub depois do envio.

### 2. Cadastrar a assinatura do app no GitHub

No repositório, vá em **Settings → Secrets and variables → Actions → New repository secret** e crie os dois segredos que estão no arquivo `LEIA-SEGREDOS.txt` da pasta da chave:

| Name | Secret |
|---|---|
| `KEYSTORE_BASE64` | todo o conteúdo do arquivo `KEYSTORE_BASE64.txt` |
| `KEYSTORE_PASSWORD` | a senha que está no `LEIA-SEGREDOS.txt` |

### 3. Colocar o servidor no ar (Render)

1. Crie uma conta em **render.com** usando **Sign in with GitHub**.
2. Clique em **New → Blueprint** e escolha o repositório `suporte-remoto`.
3. O Render vai pedir dois valores:
   - `ADMIN_PASSWORD`: a senha que **você** vai usar para entrar no painel. Escolha uma senha forte.
   - `APK_URL`: cole o endereço abaixo, trocando `SEU-USUARIO` pelo seu usuário do GitHub:
     `https://github.com/SEU-USUARIO/suporte-remoto/releases/latest/download/suporte-remoto.apk`
4. Clique em **Apply** e espere alguns minutos até aparecer **Live**.
5. Anote o endereço do servidor, algo como `https://suporte-remoto-abcd.onrender.com`.
6. (Opcional) Para colocar o nome da empresa nas páginas, edite `COMPANY_NAME` em **Environment**.

### 4. Gerar o aplicativo

1. No GitHub: **Settings → Secrets and variables → Actions → aba Variables → New repository variable**
   - Name: `SERVER_URL`
   - Value: o endereço do passo 3 trocando `https://` por `wss://` e adicionando `/ws` no final.
     Exemplo: `wss://suporte-remoto-abcd.onrender.com/ws`
2. Vá na aba **Actions → Gerar APK → Run workflow**.
3. Em uns 5 minutos o app aparece em **Releases**, no lado direito da página do repositório.

### 5. Testar

1. Abra o endereço do servidor no computador e entre com sua senha.
2. Clique em **Gerar link** e envie o link para o **seu** celular Android.
3. No celular, abra o link, toque em **Baixar aplicativo**, instale e depois toque em **Iniciar suporte**.
4. Na janela do Android, escolha **Tela inteira** e toque em **Iniciar agora**. Sua tela aparece no painel.

---

## Uso no dia a dia

1. Abra o painel, digite o nome do colaborador e clique em **Gerar link**.
2. Clique em **Enviar no WhatsApp**. O texto já vai pronto.
3. Ligue para a pessoa. Quando ela tocar em **Iniciar suporte**, a tela aparece.
4. Pelo painel você também pode **mandar uma mensagem** que aparece como notificação no celular, **salvar um print** e **encerrar** o atendimento.

O app só precisa ser instalado uma vez por celular. Depois disso, basta mandar um link novo a cada atendimento.

## Bom saber

- **Plano gratuito do Render:** o servidor "dorme" depois de 15 minutos sem uso. Ao abrir o painel, ele leva cerca de 1 minuto para acordar. Então abra o painel antes de mandar o link. Os planos pagos do Render não dormem.
- **Aviso do Google Play Protect:** como o app não está na Play Store, o Android pode mostrar um alerta na instalação. A página do link já explica como prosseguir ("Mais detalhes → Instalar mesmo assim").
- **Privacidade:** o colaborador precisa autorizar todas as vezes, e uma notificação fica visível enquanto a tela está sendo compartilhada. Ele pode tocar em **Parar** a qualquer momento. As imagens só passam pelo servidor e não são gravadas.
- **Tela bloqueada:** em versões recentes do Android, o compartilhamento para quando o celular é bloqueado. Nesse caso, mande o link de novo.
- **Atualizar o app:** qualquer alteração na pasta `android/` gera uma nova versão automaticamente. Os colaboradores instalam por cima sem perder nada, desde que você use sempre a mesma chave.
- **Links expiram** depois de 30 minutos sem uso, ou quando você clica em **Encerrar atendimento**.

## Personalizar

| O quê | Onde |
|---|---|
| Nome da empresa nas páginas | variável `COMPANY_NAME` no Render |
| Nome do app no celular | `android/app/src/main/res/values/strings.xml` |
| Ícone do app | `android/app/src/main/res/drawable/ic_launcher.xml` |
| Qualidade e taxa de imagens | início do arquivo `android/.../CaptureService.kt` (`FRAME_INTERVAL_MS`, `MAX_SHORT_SIDE`, `JPEG_QUALITY`) |

## Rodar o servidor em outro lugar (opcional)

O servidor é um programa Node.js comum. Ele funciona em qualquer VPS (com Docker: `docker build -t suporte server/` e `docker run -p 3000:3000 -e ADMIN_PASSWORD=... suporte`). Use **HTTPS** (por exemplo, atrás de Nginx ou Caddy) para o endereço ficar `wss://`.
