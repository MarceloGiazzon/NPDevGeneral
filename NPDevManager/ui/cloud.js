// Publish online (phase 2.3): put the picked app on Render + Neon by their APIs, from a screen a beginner can follow.
//
// The work is NOT done here. Three Rust commands carry it, and the CLI (`npdev host deploy --api`) decides everything:
//   cloud_keys_status / cloud_key_save / cloud_key_delete   the provider keys, kept in the OS keychain (a key goes in, never comes back)
//   host_cloud_run                                          status, suspend, resume, destroy and the dry run: ONE document, awaited
//   host_cloud_deploy_start                                 the 5 to 10 minute deploy: answers at once, progress arrives as `cloud-event`
// This file draws what they answered, ONE card at a time with ONE main button:
//   keys missing -> "Connect your accounts" | ready -> "Ready to publish" | running -> the six steps | online | not finished | error.
// The light-screen rule applies: a short title, one plain sentence, long text in a closed <details>, forms closed until needed.
//
// A key value is held in a local variable only while it is sent: the input is emptied the moment Save is pressed, nothing is stored
// in the page, and no answer ever carries one back.
//
// Text: every string is a {en, pt} pair read through NPDevI18n.t (this file is in check-manager-i18n.py's BILINGUAL_SCRIPTS).
// An error from the CLI is `{ok:false, error:{code, message, fix, details}}`; the Manager had no code -> text map before this one.

(function () {
  "use strict";
  const invoke = (name, args) => window.__TAURI__.core.invoke(name, args);
  const listen = (name, cb) => window.__TAURI__.event.listen(name, cb);
  const t = (obj) => (window.NPDevI18n ? window.NPDevI18n.t(obj) : obj.en);
  const lang = () => (window.NPDevI18n && window.NPDevI18n.lang) || "en";
  const fmt = (obj, params) => t(obj).replace(/\{(\w+)\}/g, (m, k) => (params && k in params ? String(params[k]) : m));
  const L = (en, pt) => ({ en, pt });
  // A message kept in state is either a plain string (it came from Rust) or a {en, pt} pair: the pair is resolved when it is
  // drawn, so a language switch re-words it instead of leaving the old language on screen.
  const tx = (v) => (typeof v === "string" ? v : t(v));
  const byId = (id) => document.getElementById(id);

  const PROVIDERS = ["render", "neon", "github"];
  const NAME = { render: "Render", neon: "Neon", github: "GitHub" };
  // Portuguese needs the article of the provider's name; English ignores these parameters.
  function pp(p) {
    const pt = lang() === "pt";
    const male = p === "github";
    return { provider: NAME[p] || p, art: pt ? (male ? "O" : "A") : "", de: pt ? (male ? "do" : "da") : "", com: pt ? (male ? "com o" : "com a") : "" };
  }
  const KEY_PAGE = {
    render: "https://dashboard.render.com/u/settings#api-keys",
    neon: "https://console.neon.tech/app/settings/api-keys",
    github: "https://github.com/settings/tokens/new?scopes=public_repo,repo,delete_repo",
  };
  const STEP_IDS = ["prepare", "repository", "code", "database", "service", "online"];
  const MARK = { pending: "·", running: "…", done: "✓", skipped: "–", error: "✗" };
  const ANNOUNCE_MS = 6000;

  const TEXT = {
    title: L("Publish online", "Publicar na nuvem"),
    lead: L("Put your app on the internet so that anyone you choose can open it, using free plans.",
      "Coloque o seu app na internet para que quem você escolher possa abri-lo, usando planos gratuitos."),
    howSummary: L("How does this work?", "Como isso funciona?"),
    howFree: L("Only free plans are used: Render runs your app and Neon keeps its data.",
      "Só são usados planos gratuitos: a Render executa o seu app e a Neon guarda os dados dele."),
    howSleep: L("A free app goes to sleep after about 15 minutes without visitors and wakes up in about a minute when someone opens it.",
      "Um app gratuito dorme depois de uns 15 minutos sem visitas e acorda em cerca de um minuto quando alguém o abre."),
    howOpen: L("Publishing takes 5 to 10 minutes. Keep this window open until it finishes.",
      "Publicar leva de 5 a 10 minutos. Mantenha esta janela aberta até terminar."),
    howKeys: L("Your keys stay in this computer's secure store. They are never shown again and never put inside your app.",
      "As suas chaves ficam no cofre seguro deste computador. Elas nunca são mostradas de novo nem colocadas dentro do seu app."),
    guideLink: L("Prefer to do it by hand? Open the step-by-step guide", "Prefere fazer à mão? Abra o passo a passo"),
    loading: L("Looking at your app…", "Olhando o seu app…"),
    working: L("Working…", "Trabalhando…"),
    close: L("Close", "Fechar"),
    cancel: L("Cancel", "Cancelar"),
    save: L("Save", "Salvar"),

    noAppTitle: L("Choose an app", "Escolha um app"),
    noAppText: L("Pick the app you want to publish first.", "Escolha primeiro o app que você quer publicar."),
    noAppButton: L("Choose an app", "Escolher um app"),
    notBuiltTitle: L("Build it first", "Gere o app antes"),
    notBuiltText: L("{name} has not been built yet. Build it, then come back here.", "{name} ainda não foi gerado. Gere o app e depois volte aqui."),
    notBuiltButton: L("Open Start & stop", "Abrir Iniciar e parar"),

    keysTitle: L("Connect your accounts", "Conecte as suas contas"),
    keysText: L("NPDev needs a key from Render and from Neon to publish for you.",
      "O NPDev precisa de uma chave da Render e outra da Neon para publicar por você."),
    required: L("Required", "Obrigatória"),
    optional: L("Optional: only if NPDev should create the repository for you", "Opcional: só se o NPDev for criar o repositório para você"),
    connected: L("Connected", "Conectada"),
    addKey: L("Add key", "Adicionar chave"),
    replaceKey: L("Replace", "Trocar"),
    removeKey: L("Remove key", "Remover chave"),
    addKeyMain: L("Add the {provider} key", "Adicionar a chave {de} {provider}"),
    replaceKeyMain: L("Replace the {provider} key", "Trocar a chave {de} {provider}"),
    keyLabel: L("{provider} key", "Chave {de} {provider}"),
    keyPaste: L("Paste the key here", "Cole a chave aqui"),
    keyHelp: L("Where do I get this key?", "Onde consigo esta chave?"),
    keyOpen: L("Open the {provider} key page", "Abrir a página de chaves {de} {provider}"),
    keySaved: L("Key saved. It will not be shown again.", "Chave salva. Ela não será mostrada de novo."),
    keyRemoved: L("Key removed.", "Chave removida."),
    keyEmpty: L("Paste the key first.", "Cole a chave primeiro."),
    keysFold: L("Your keys", "Suas chaves"),
    keyStepRender: [
      L("Sign in to Render and open your account settings.", "Entre na Render e abra as configurações da sua conta."),
      L("Open API Keys and choose Create API Key. Any name will do.", "Abra API Keys e escolha Create API Key. Qualquer nome serve."),
      L("Copy the key and paste it here.", "Copie a chave e cole aqui."),
    ],
    keyStepNeon: [
      L("Sign in to Neon and open your account settings.", "Entre na Neon e abra as configurações da sua conta."),
      L("Open API keys and choose Create new API key. Any name will do.", "Abra API keys e escolha Create new API key. Qualquer nome serve."),
      L("Copy the key and paste it here.", "Copie a chave e cole aqui."),
    ],
    keyStepGithub: [
      L("Use the button below. Sign in to GitHub if it asks.", "Use o botão abaixo. Entre no GitHub se ele pedir."),
      L("The permissions NPDev needs are already ticked. Choose Generate token at the end of the page.",
        "As permissões de que o NPDev precisa já vêm marcadas. Escolha Generate token no fim da página."),
      L("Copy the token and paste it here. GitHub shows it only once.", "Copie o token e cole aqui. O GitHub só mostra o token uma vez."),
    ],

    readyTitle: L("Ready to publish", "Pronto para publicar"),
    readyText: L("Put {name} on the internet using free plans.", "Coloque {name} na internet usando planos gratuitos."),
    publish: L("Publish", "Publicar"),
    publishAgain: L("Publish again", "Publicar de novo"),
    moreSummary: L("More options", "Mais opções"),
    codeLegend: L("Where should your code go?", "Onde o seu código deve ficar?"),
    optCreate: L("Create a repository for me", "Criar um repositório para mim"),
    optCreateHint: L("It is private unless you tick the box below.", "Ele fica privado, a menos que você marque a caixa abaixo."),
    optCreateNeeds: L("This needs your GitHub key.", "Isto precisa da sua chave do GitHub."),
    optPublic: L("Make the repository public", "Deixar o repositório público"),
    optExisting: L("I already have an empty repository", "Eu já tenho um repositório vazio"),
    repoLabel: L("Repository address", "Endereço do repositório"),
    needGithub: L("Add your GitHub key so NPDev can create the repository, or choose the empty repository option.",
      "Adicione a sua chave do GitHub para o NPDev criar o repositório ou escolha a opção do repositório vazio."),
    needRepo: L("Type the address of your empty repository first.", "Digite primeiro o endereço do seu repositório vazio."),
    planButton: L("Show what will happen", "Mostrar o que vai acontecer"),
    planLooking: L("Looking…", "Olhando…"),
    planIntro: L("Nothing was created. When you press Publish, NPDev will:", "Nada foi criado. Quando você apertar Publicar, o NPDev vai:"),
    planStep: {
      "github-create-repo": L("Create a private repository on GitHub", "Criar um repositório privado no GitHub"),
      "github-create-repo-public": L("Create a public repository on GitHub", "Criar um repositório público no GitHub"),
      "git-push": L("Put your code on the repository", "Colocar o seu código no repositório"),
      "neon-create-project": L("Create a free database on Neon", "Criar um banco de dados gratuito na Neon"),
      "render-create-service": L("Create a free online service on Render", "Criar um serviço online gratuito na Render"),
      "render-update": L("Update the service that already exists on Render", "Atualizar o serviço que já existe na Render"),
      "wait-live": L("Wait until the app answers", "Esperar o app responder"),
    },

    runTitle: L("Publishing your app", "Publicando o seu app"),
    runText: L("Keep this window open. This usually takes 5 to 10 minutes.", "Mantenha esta janela aberta. Isso costuma levar de 5 a 10 minutos."),
    publishing: L("Publishing…", "Publicando…"),
    logSummary: L("Technical log", "Registro técnico"),
    runDone: L("Your app is online.", "O seu app está no ar."),
    already: L("already there", "já existia"),
    stepName: {
      prepare: L("Getting the app ready", "Preparando o app"),
      repository: L("Setting up the repository", "Preparando o repositório"),
      code: L("Putting your code there", "Enviando o seu código"),
      database: L("Creating the database", "Criando o banco de dados"),
      service: L("Creating the online service", "Criando o serviço online"),
      online: L("Waiting for it to go online", "Esperando ficar no ar"),
    },
    stateWord: {
      pending: L("waiting", "aguardando"), running: L("in progress", "em andamento"), done: L("done", "pronto"),
      skipped: L("not needed", "não precisou"), error: L("failed", "falhou"),
    },

    onlineTitle: L("Your app is online", "Seu app está no ar"),
    startingTitle: L("Almost online", "Quase no ar"),
    startingText: L("It is still starting. This can take a minute.", "Ele ainda está iniciando. Isso pode levar um minuto."),
    pausedTitle: L("Your app is paused", "Seu app está pausado"),
    pausedText: L("Nobody can open it until you resume. Nothing was deleted.", "Ninguém consegue abri-lo até você retomar. Nada foi apagado."),
    open: L("Open", "Abrir"),
    copyAddress: L("Copy address", "Copiar endereço"),
    copied: L("Copied", "Copiado"),
    copyFailed: L("Could not copy", "Não consegui copiar"),
    checkAgain: L("Check again", "Verificar de novo"),
    resume: L("Resume", "Retomar"),
    pause: L("Pause the app", "Pausar o app"),
    pauseHint: L("Nobody can open it until you resume. Nothing is deleted.", "Ninguém consegue abri-lo até você retomar. Nada é apagado."),
    loginLine: L("Your login key is saved on this computer.", "A sua chave de acesso está salva neste computador."),
    showWhere: L("Show where", "Mostrar onde"),
    copyPath: L("Copy path", "Copiar caminho"),
    deleteButton: L("Delete from the internet…", "Apagar da internet…"),
    deleteHint: L("Removes what NPDev created online. Your app on this computer stays.", "Remove o que o NPDev criou online. O app que está neste computador continua."),
    nPaused: L("Paused. Nobody can open it until you resume.", "Pausado. Ninguém consegue abri-lo até você retomar."),
    nResumed: L("Resumed. It may take a minute to answer.", "Retomado. Pode levar um minuto para responder."),
    nStillStarting: L("Still starting. Wait a minute and check again.", "Ainda iniciando. Espere um minuto e verifique de novo."),
    nDeleted: L("The online app was deleted. Your keys stay saved.", "O app online foi apagado. As suas chaves continuam salvas."),
    nPartial: L("Some parts could not be deleted:", "Algumas partes não puderam ser apagadas:"),
    nByHand: L("Do this by hand:", "Faça isto à mão:"),
    unfinishedTitle: L("Not finished", "Não terminou"),
    unfinishedText: L("The last publish stopped before the end. Publish again to continue where it stopped.",
      "A última publicação parou antes do fim. Publique de novo para continuar de onde parou."),

    delTitle: L("Delete from the internet?", "Apagar da internet?"),
    delIntro: L("This removes what NPDev created online for {name}:", "Isto remove o que o NPDev criou online para {name}:"),
    delSafe: L("The app on this computer is not touched.", "O app que está neste computador não é tocado."),
    delType: L("Type {name} to confirm", "Digite {name} para confirmar"),
    delGo: L("Delete", "Apagar"),
    delBusy: L("Deleting…", "Apagando…"),
    kind: { render: L("Online service on Render", "Serviço online na Render"), neon: L("Database on Neon", "Banco de dados na Neon"),
      github: L("Repository on GitHub", "Repositório no GitHub") },
    kindShort: { render: L("Render service", "serviço da Render"), neon: L("Neon database", "banco de dados da Neon"),
      github: L("GitHub repository", "repositório do GitHub") },
    kindWarn: {
      render: L("It is deleted for good and cannot be restored.", "É apagado de vez e não dá para restaurar."),
      neon: L("It holds all the app's data. Neon keeps a deleted database for 7 days, then it is gone.",
        "Ele guarda todos os dados do app. A Neon guarda um banco apagado por 7 dias e depois ele some."),
      github: L("It is deleted from GitHub. This needs a GitHub key allowed to delete repositories; if not, delete it on github.com yourself.",
        "É apagado do GitHub. Isso precisa de uma chave do GitHub com permissão de apagar repositórios; se não houver, apague-o você mesmo em github.com."),
    },

    ownerTitle: L("Choose a workspace", "Escolha um espaço de trabalho"),
    ownerText: L("Your Render key reaches more than one workspace. Pick the one that should own this app.",
      "A sua chave da Render alcança mais de um espaço de trabalho. Escolha o que deve ficar com este app."),
    continue: L("Continue", "Continuar"),

    errGeneric: L("Something went wrong", "Algo deu errado"),
    tryAgain: L("Try again", "Tentar de novo"),
    openShare: L("Open Share", "Abrir Compartilhar"),
    openRun: L("Open Start & stop", "Abrir Iniciar e parar"),
    reviewOptions: L("Review the options", "Rever as opções"),
    clearRecord: L("Clear the record", "Limpar o registro"),
    openGuide: L("Open the step-by-step guide", "Abrir o passo a passo"),
    details: L("Technical details", "Detalhes técnicos"),
    undone: L("NPDev undid: {list}.", "O NPDev desfez: {list}."),
    leftBehind: L("These were left behind:", "Isto ficou para trás:"),
  };

  const prov = (d) => (d && PROVIDERS.includes(d.provider) ? d.provider : "render");
  const TITLE_KEY = L("A key is missing", "Falta uma chave");
  const TITLE_CODE = L("Where should your code go?", "Onde o seu código deve ficar?");
  const TITLE_REPO = L("Check the repository", "Confira o repositório");
  const TITLE_TRY = L("It did not work", "Não deu certo");
  // code -> what the person reads. `action` names what the main button does; the CLI's own message and fix stay in the closed details.
  const ERR = {
    NO_TOKEN: (d) => ({ title: TITLE_KEY, p: pp(prov(d)), action: { kind: "addKey", provider: prov(d) },
      text: L("NPDev needs your {provider} key to do this. Add it and try again.", "O NPDev precisa da sua chave {de} {provider} para fazer isto. Adicione-a e tente de novo.") }),
    NO_GITHUB_TOKEN: () => ({ title: TITLE_KEY, p: pp("github"), action: { kind: "addKey", provider: "github" },
      text: L("NPDev needs your GitHub key to create the repository for you. Add it, or give the address of an empty repository instead.",
        "O NPDev precisa da sua chave do GitHub para criar o repositório para você. Adicione-a ou informe o endereço de um repositório vazio.") }),
    NEEDS_CODE_PATH: () => ({ title: TITLE_CODE, action: { kind: "options" },
      text: L("NPDev needs a place to keep your code. Let it create a repository, or give the address of an empty one.",
        "O NPDev precisa de um lugar para guardar o seu código. Deixe que ele crie um repositório ou informe o endereço de um vazio.") }),
    BAD_REPO_URL: () => ({ title: TITLE_REPO, action: { kind: "options" },
      text: L("That address does not look like a repository. Copy it from the Code button on GitHub.",
        "Esse endereço não parece ser de um repositório. Copie-o do botão Code no GitHub.") }),
    REPO_NOT_EMPTY: () => ({ title: TITLE_REPO, action: { kind: "options" },
      text: L("That repository already has files. Create a new, empty one and use its address.",
        "Esse repositório já tem arquivos. Crie um novo, vazio, e use o endereço dele.") }),
    OWNER_NOT_FOUND: () => ({ title: L("Workspace not found", "Espaço de trabalho não encontrado"), action: { kind: "retry", pre: () => { state.workspace = null; } },
      text: L("The Render workspace you chose was not found. Try again and choose another.",
        "O espaço de trabalho da Render que você escolheu não foi encontrado. Tente de novo e escolha outro.") }),
    NO_WORKSPACE: () => ({ title: L("No workspace found", "Nenhum espaço de trabalho"), p: pp("render"), action: { kind: "replaceKey", provider: "render" },
      text: L("This Render key does not reach any workspace. Check that it belongs to the right Render account, or replace it.",
        "Esta chave da Render não alcança nenhum espaço de trabalho. Veja se ela é da conta certa da Render ou troque a chave.") }),
    NAME_TAKEN: () => ({ title: L("That name is taken", "Esse nome já está em uso"), action: { kind: "retry" },
      text: L("A service with this app's name already exists on Render and NPDev did not create it. Rename this app or delete the other service, then try again.",
        "Já existe na Render um serviço com o nome deste app e não foi o NPDev que o criou. Troque o nome deste app ou apague o outro serviço e tente de novo.") }),
    NAME_MISMATCH: () => ({ title: L("The name does not match", "O nome não confere"), action: { kind: "retry" },
      text: L("The name you typed is not the app's name. Nothing was deleted.", "O nome digitado não é o nome do app. Nada foi apagado.") }),
    NOT_DEPLOYED: () => ({ title: L("Not online yet", "Ainda não está no ar"), action: { kind: "refresh" },
      text: L("This app is not online yet, so there is nothing to change.", "Este app ainda não está no ar, então não há o que mudar.") }),
    SERVICE_GONE: () => ({ title: L("The service is gone", "O serviço não existe mais"), action: { kind: "delete" },
      text: L("The online service no longer exists on Render, probably because it was deleted there. Clear the record, then publish again.",
        "O serviço online não existe mais na Render, provavelmente porque foi apagado lá. Limpe o registro e publique de novo.") }),
    GIT_MISSING: () => ({ title: L("Git is missing", "Falta o Git"), action: { kind: "retry" },
      text: L("NPDev needs Git to put your code on the repository, and it is not installed on this computer. Install it from git-scm.com, then try again.",
        "O NPDev precisa do Git para colocar o seu código no repositório e ele não está instalado neste computador. Instale-o em git-scm.com e tente de novo.") }),
    GIT_FAILED: () => ({ title: L("The code did not go up", "O código não subiu"), action: { kind: "retry" },
      text: L("NPDev could not put your code on the repository. Check that you are signed in to Git and may write to that repository.",
        "O NPDev não conseguiu colocar o seu código no repositório. Veja se você está conectado ao Git e se pode escrever nesse repositório.") }),
    GIT_TIMEOUT: () => ({ title: L("The code did not go up", "O código não subiu"), action: { kind: "retry" },
      text: L("Putting the code on the repository took too long. Check your internet connection and your Git sign-in, then try again.",
        "Colocar o código no repositório demorou demais. Veja a sua conexão com a internet e o seu login do Git e tente de novo.") }),
    ENGINE_MISMATCH: () => ({ title: L("Wrong kind of database", "Tipo de banco de dados errado"), action: { kind: "share" },
      text: L("The free online plan needs this app to use a Postgres database. Open Share to change that, then come back.",
        "O plano online gratuito exige que este app use um banco de dados Postgres. Abra Compartilhar para mudar isso e volte aqui.") }),
    TARGET_NOT_SUPPORTED: () => ({ title: L("Another way to share", "Outro jeito de compartilhar"), action: { kind: "share" },
      text: L("This app is set up for a different kind of hosting. Open Share and choose Render + Neon first.",
        "Este app está configurado para outro tipo de hospedagem. Abra Compartilhar e escolha primeiro Render + Neon.") }),
    NO_DEFINITION: () => ({ title: L("Pick a way to share", "Escolha como compartilhar"), action: { kind: "share" },
      text: L("This app has no sharing plan yet. Open Share and choose Render + Neon.",
        "Este app ainda não tem um plano de compartilhamento. Abra Compartilhar e escolha Render + Neon.") }),
    NOT_GENERATED: () => ({ title: L("Build it first", "Gere o app antes"), action: { kind: "build" },
      text: L("This app has not been built yet. Build it, then come back here.", "Este app ainda não foi gerado. Gere-o e depois volte aqui.") }),
    EXPORT_FAILED: () => ({ title: L("The app could not be prepared", "Não foi possível preparar o app"), action: { kind: "retry" },
      text: L("NPDev could not prepare the app's files. Build the app again, then try again.",
        "O NPDev não conseguiu preparar os arquivos do app. Gere o app de novo e tente outra vez.") }),
    NEEDS_ENV: () => ({ title: L("A setting is missing", "Falta uma configuração"), action: { kind: "guide" },
      text: L("This app needs settings that NPDev cannot fill in by itself, so it cannot be published from here. The step-by-step guide shows how to do it by hand.",
        "Este app precisa de configurações que o NPDev não consegue preencher sozinho, então não dá para publicá-lo daqui. O passo a passo mostra como fazer à mão.") }),
    STATE_UNREADABLE: () => ({ title: L("NPDev lost its notes", "O NPDev perdeu as anotações"), action: { kind: "retry" },
      text: L("NPDev could not read what it saved about this app's online copy. The technical details tell which file to look at.",
        "O NPDev não conseguiu ler o que anotou sobre a cópia online deste app. Os detalhes técnicos dizem qual arquivo conferir.") }),
    BAD_API_URL: () => ({ title: L("Wrong provider address", "Endereço do provedor errado"), action: { kind: "retry" },
      text: L("The address set up to reach a provider is not valid. Remove the custom address setting on this computer and try again.",
        "O endereço configurado para falar com um provedor não é válido. Remova a configuração de endereço personalizado neste computador e tente de novo.") }),
    PROVIDER_ERROR: (d) => {
      const pv = prov(d);
      const p = pp(pv);
      const s = d && d.status;
      if (s === 401 || s === 403) {
        return { title: L("{provider} refused the key", "{art} {provider} recusou a chave"), p, action: { kind: "replaceKey", provider: pv },
          text: L("The key may be wrong, expired or missing a permission. Create a new one and replace it.",
            "A chave pode estar errada, vencida ou sem alguma permissão. Crie uma nova e troque-a.") };
      }
      if (s === 402) {
        return { title: L("{provider} asks for payment", "{art} {provider} pediu pagamento"), p, action: { kind: "retry" },
          text: L("NPDev only uses free plans, so nothing was bought. Check your {provider} account and try again.",
            "O NPDev só usa planos gratuitos, então nada foi comprado. Veja a sua conta {de} {provider} e tente de novo.") };
      }
      if (s === 429) {
        return { title: L("Too many requests", "Pedidos demais"), p, action: { kind: "retry" },
          text: L("{provider} asked NPDev to slow down. Wait a few minutes and try again.",
            "{art} {provider} pediu ao NPDev para ir mais devagar. Espere alguns minutos e tente de novo.") };
      }
      if (s == null) {
        return { title: L("No internet?", "Sem internet?"), p, action: { kind: "retry" },
          text: L("NPDev could not reach {provider}. Check your internet connection and try again.",
            "O NPDev não conseguiu falar {com} {provider}. Veja a sua conexão com a internet e tente de novo.") };
      }
      return { title: L("{provider} had a problem", "{art} {provider} teve um problema"), p, action: { kind: "retry" },
        text: L("{provider} did not finish the request. Try again in a few minutes.", "{art} {provider} não terminou o pedido. Tente de novo em alguns minutos.") };
    },
  };

  // ---------------------------------------------------------------------------------------------- state
  const state = {
    appDir: null, name: "",
    keys: null,                 // {render, neon, github}: is a key stored (never the key)
    editing: null, keyMsg: null,
    mode: null, repo: "", isPublic: false, workspace: null, hint: null,
    plan: null, planBusy: false, planError: null,
    notice: null,               // {tone, text, lines}
    transient: null,            // {doc, retry}: an error that is not a failed deploy
    folds: {},                  // which <details> are open: they all start closed
    showPath: false, busy: null, focus: null,
  };
  const runs = new Map();       // appDir -> a deploy in flight: {lines, steps, note}
  const errors = new Map();     // appDir -> {doc, retry}: a deploy that failed; stays until the person answers it
  const statuses = new Map();   // appDir -> the last status document
  const results = new Map();    // appDir -> the last "deploy done" document (it knows the keys file)
  let seq = 0;
  let lastAnnounce = 0;
  let flashTimer = null;
  let deleting = null;          // {plan, busy, error}

  function el(tag, attrs, ...kids) {
    const n = document.createElement(tag);
    for (const [k, v] of Object.entries(attrs || {})) {
      if (v == null || v === false) continue;
      if (k === "class") n.className = v;
      else if (k === "text") n.textContent = v;
      else if (k.startsWith("on")) n.addEventListener(k.slice(2), v);
      else n.setAttribute(k, v === true ? "" : String(v));
    }
    for (const c of kids.flat()) if (c != null && c !== false) n.append(c);
    return n;
  }

  const visible = () => { const s = byId("screen-cloud"); return !!s && !s.hidden; };
  const go = (screen) => { if (window.__npdevShowScreen) window.__npdevShowScreen(screen); };
  const leaf = (p) => String(p || "").replace(/[\\/]+$/, "").split(/[\\/]/).pop();
  const isRunning = (d) => runs.has(d);
  const synthError = (err) => ({ ok: false, exitCode: 1, error: { code: "MANAGER_ERROR", message: String(err), fix: "", details: {} } });

  function readApp() {
    const ws = window.NPDevWorkspace && window.NPDevWorkspace.current ? window.NPDevWorkspace.current() : null;
    const prev = state.appDir;
    state.appDir = ws && ws.appDir ? ws.appDir : null;
    state.name = ws ? ws.name || leaf(ws.directory || ws.appDir) : "";
    if (prev !== state.appDir) {
      Object.assign(state, { plan: null, planError: null, planBusy: false, transient: null, notice: null, workspace: null, hint: null, showPath: false, busy: null, folds: {}, editing: null, keyMsg: null });
    }
  }

  function curErr() { return errors.get(state.appDir) || state.transient; }
  function dismiss() { errors.delete(state.appDir); state.transient = null; }
  function setTransient(doc, retry) { state.transient = { doc, retry }; }

  // ---------------------------------------------------------------------------------------------- talking to Rust
  async function loadKeys() {
    const k = await invoke("cloud_keys_status");
    return { render: !!(k && k.render), neon: !!(k && k.neon), github: !!(k && k.github) };
  }

  async function runCli(extra) {
    try {
      const doc = await invoke("host_cloud_run", Object.assign({ appDir: state.appDir }, extra));
      return doc && typeof doc === "object" ? doc : synthError("no answer");
    } catch (err) {
      return synthError(err);
    }
  }

  async function loadData() {
    const appDir = state.appDir;
    const mine = ++seq;
    state.transient = null;
    try {
      state.keys = await loadKeys();
    } catch (err) {
      state.keys = state.keys || { render: false, neon: false, github: false };
      setTransient(synthError(err), loadData);
      render();
      return;
    }
    if (appDir && state.keys.render && state.keys.neon && !isRunning(appDir)) {
      const doc = await runCli({ action: "status" });
      if (mine !== seq || appDir !== state.appDir) return;
      if (doc.ok === false) setTransient(doc, loadData);
      else statuses.set(appDir, doc);
    }
    render();
  }

  async function refresh() {
    readApp();
    state.notice = null;
    state.transient = null;
    render();
    if (state.appDir) await loadData();
  }

  // ---------------------------------------------------------------------------------------------- the keys
  function openKey(p, manage) {
    state.editing = p;
    state.keyMsg = null;
    state.focus = "cloud-key-" + p;
    if (manage) { state.folds.keys = true; state.folds.more = true; }
    render();
  }

  async function saveKey(p, input) {
    const value = input.value.trim();
    input.value = ""; // the box is empty from this moment on, whatever happens
    if (!value) { state.keyMsg = { provider: p, text: TEXT.keyEmpty, bad: true }; state.focus = "cloud-key-" + p; render(); return; }
    try {
      await invoke("cloud_key_save", { provider: p, value });
      state.editing = null;
      state.keyMsg = { provider: p, text: TEXT.keySaved };
    } catch (err) {
      state.keyMsg = { provider: p, text: String(err), bad: true };
      state.focus = "cloud-key-" + p;
    }
    await loadData();
  }

  async function removeKey(p) {
    try {
      await invoke("cloud_key_delete", { provider: p });
      state.keyMsg = { provider: p, text: TEXT.keyRemoved };
    } catch (err) {
      state.keyMsg = { provider: p, text: String(err), bad: true };
    }
    await loadData();
  }

  function openUrl(url) { invoke("open_url", { url }).catch(() => {}); }

  function keyForm(p) {
    const input = el("input", { type: "password", id: "cloud-key-" + p, class: "cloud-keyinput", autocomplete: "off", spellcheck: "false",
      "aria-label": fmt(TEXT.keyLabel, pp(p)), placeholder: t(TEXT.keyPaste) });
    const steps = { render: TEXT.keyStepRender, neon: TEXT.keyStepNeon, github: TEXT.keyStepGithub }[p];
    return el("form", { class: "cloud-keyform", onsubmit: (ev) => { ev.preventDefault(); saveKey(p, input); } },
      input,
      el("div", { class: "cloud-row" },
        el("button", { type: "submit", class: "primary", text: t(TEXT.save) }),
        el("button", { type: "button", text: t(TEXT.cancel), onclick: () => { state.editing = null; state.keyMsg = null; render(); } })),
      fold("keyhelp-" + p, t(TEXT.keyHelp),
        el("ol", null, steps.map((s) => el("li", { text: t(s) }))),
        el("button", { type: "button", text: fmt(TEXT.keyOpen, pp(p)), onclick: () => openUrl(KEY_PAGE[p]) })));
  }

  function keyRows(list, manage) {
    const wrap = el("div", { class: "cloud-keys" });
    for (const p of list) {
      const on = !!(state.keys && state.keys[p]);
      const actions = el("div", { class: "cloud-keyactions" });
      if (on) {
        actions.append(el("span", { class: "cloud-ok" }, t(TEXT.connected), " ", el("span", { "aria-hidden": "true", text: "✓" })));
        if (manage) {
          actions.append(el("button", { type: "button", text: t(TEXT.replaceKey), "aria-label": t(TEXT.replaceKey) + ": " + NAME[p], onclick: () => openKey(p, false) }));
          actions.append(el("button", { type: "button", class: "destructive", text: t(TEXT.removeKey), "aria-label": t(TEXT.removeKey) + ": " + NAME[p], onclick: () => removeKey(p) }));
        }
      } else {
        actions.append(el("button", { type: "button", text: t(TEXT.addKey), "aria-label": t(TEXT.addKey) + ": " + NAME[p], onclick: () => openKey(p, false) }));
      }
      const row = el("div", { class: "cloud-keyrow", "data-provider": p },
        el("div", { class: "cloud-keyname" }, el("strong", { text: NAME[p] }), el("span", { class: "cloud-muted", text: t(p === "github" ? TEXT.optional : TEXT.required) })),
        actions);
      if (state.editing === p) row.append(keyForm(p));
      if (state.keyMsg && state.keyMsg.provider === p) {
        row.append(el("p", { class: "cloud-msg" + (state.keyMsg.bad ? " bad" : ""), role: state.keyMsg.bad ? "alert" : "status", text: tx(state.keyMsg.text) }));
      }
      wrap.append(row);
    }
    return wrap;
  }

  // ---------------------------------------------------------------------------------------------- a closed fold
  function fold(id, summary, ...kids) {
    const d = el("details", { class: "cloud-fold", "data-fold": id });
    if (state.folds[id]) d.open = true;
    d.addEventListener("toggle", () => { state.folds[id] = d.open; });
    d.append(el("summary", { text: summary }), ...kids);
    return d;
  }

  // ---------------------------------------------------------------------------------------------- what to publish with
  const effMode = () => state.mode || (state.keys && state.keys.github ? "create" : "existing");

  function codeArgs() {
    const out = {};
    if (effMode() === "existing") { if (state.repo.trim()) out.repo = state.repo.trim(); }
    else if (state.isPublic) out.public = true;
    if (state.workspace) out.workspace = state.workspace;
    return out;
  }

  function codeChoice() {
    const mode = effMode();
    const pick = (value) => () => { state.mode = value; state.hint = null; state.focus = "cloud-code-" + value; render(); };
    const create = el("input", { type: "radio", name: "cloud-code", id: "cloud-code-create", value: "create", onchange: pick("create") });
    create.checked = mode === "create";
    const existing = el("input", { type: "radio", name: "cloud-code", id: "cloud-code-existing", value: "existing", onchange: pick("existing") });
    existing.checked = mode === "existing";
    const box = el("fieldset", { class: "cloud-code" }, el("legend", { text: t(TEXT.codeLegend) }),
      el("label", { class: "cloud-opt" }, create, " ", t(TEXT.optCreate)));
    if (mode === "create") {
      if (state.keys && state.keys.github) {
        const pub = el("input", { type: "checkbox", id: "cloud-public", onchange: (ev) => { state.isPublic = ev.target.checked; } });
        pub.checked = state.isPublic;
        box.append(el("p", { class: "cloud-muted cloud-sub", text: t(TEXT.optCreateHint) }), el("label", { class: "cloud-sub" }, pub, " ", t(TEXT.optPublic)));
      } else {
        box.append(el("p", { class: "cloud-muted cloud-sub", text: t(TEXT.optCreateNeeds) }),
          el("button", { type: "button", class: "cloud-sub", text: fmt(TEXT.addKeyMain, pp("github")), onclick: () => openKey("github", true) }));
      }
    }
    box.append(el("label", { class: "cloud-opt" }, existing, " ", t(TEXT.optExisting)));
    if (mode === "existing") {
      const repo = el("input", { type: "text", id: "cloud-repo", class: "cloud-sub cloud-repo", autocomplete: "off", spellcheck: "false",
        "aria-label": t(TEXT.repoLabel), placeholder: "https://github.com/you/your-app", oninput: (ev) => {
        state.repo = ev.target.value;
        if (state.hint) { state.hint = null; const m = ev.target.parentNode.querySelector(".cloud-msg.bad"); if (m) m.remove(); } // typing answers the reminder
      } });
      repo.value = state.repo;
      box.append(repo);
    }
    if (state.hint) box.append(el("p", { class: "cloud-msg bad", role: "alert", text: t(state.hint) }));
    return box;
  }

  function planBlock() {
    const out = el("div", { class: "cloud-plan" });
    out.append(el("button", { type: "button", id: "cloud-plan-btn", text: t(state.planBusy ? TEXT.planLooking : TEXT.planButton), onclick: showPlan }));
    if (state.planBusy) out.lastChild.disabled = true;
    if (state.planError) out.append(el("p", { class: "cloud-msg bad", role: "alert", text: describe(state.planError).text }));
    if (state.plan) {
      const steps = Array.isArray(state.plan.steps) ? state.plan.steps : [];
      out.append(el("p", { class: "cloud-muted", text: t(TEXT.planIntro) }),
        el("ol", { class: "cloud-planlist" }, steps.map((s) => {
          const key = s.step === "github-create-repo" && s.private === false ? "github-create-repo-public" : s.step;
          return el("li", { text: TEXT.planStep[key] ? t(TEXT.planStep[key]) : String(s.step || "").replace(/-/g, " ") });
        })));
    }
    return out;
  }

  async function showPlan() {
    state.planBusy = true; state.planError = null; state.plan = null; state.folds.more = true;
    render();
    const doc = await runCli(Object.assign({ action: "deploy", dryRun: true }, codeArgs()));
    state.planBusy = false;
    if (doc.ok === false) state.planError = doc; else state.plan = doc;
    state.focus = "cloud-plan-btn";
    render();
  }

  // ---------------------------------------------------------------------------------------------- deploy
  function newRun() {
    const steps = {};
    for (const id of STEP_IDS) steps[id] = { status: "pending", detail: null };
    steps.prepare.status = "running";
    return { lines: [], steps, note: "" };
  }

  // The CLI's progress lines are English; each begins one of the six steps. A line that matches none is kept as a raw note.
  function stepFor(line) {
    if (line.startsWith("exported ")) return { done: "prepare" };
    if (line.startsWith("creating the repository")) return { start: "repository" };
    if (line.startsWith("putting the code on the repository")) return { start: "code" };
    if (line.startsWith("the Neon database already exists")) return { start: "database", detail: "already" };
    if (line.startsWith("creating the Neon database")) return { start: "database" };
    if (line.startsWith("the Render service exists")) return { start: "service", detail: "already" };
    if (line.startsWith("creating the Render service")) return { start: "service" };
    if (line.startsWith("waiting for Render")) return { start: "online" };
    return null;
  }

  function applyLine(run, line) {
    const hit = stepFor(line);
    if (!hit) { run.note = line; return; }
    if (hit.done) { run.steps[hit.done].status = "done"; return; }
    const at = STEP_IDS.indexOf(hit.start);
    STEP_IDS.forEach((id, i) => {
      const s = run.steps[id];
      if (i < at) s.status = s.status === "running" ? "done" : s.status === "pending" ? "skipped" : s.status;
    });
    run.steps[hit.start].status = "running";
    if (hit.detail) run.steps[hit.start].detail = hit.detail;
  }

  function finishSteps(run, ok) {
    for (const id of STEP_IDS) {
      const s = run.steps[id];
      if (ok) s.status = s.status === "pending" && id === "repository" ? "skipped" : "done";
      else if (s.status === "running") s.status = "error";
    }
  }

  function deployArgs() {
    const a = Object.assign({ appDir: state.appDir }, codeArgs());
    return a;
  }

  async function startDeploy() {
    const appDir = state.appDir;
    dismiss();
    state.notice = null;
    runs.set(appDir, newRun());
    render();
    try {
      await invoke("host_cloud_deploy_start", deployArgs());
    } catch (err) {
      if (!/already running/i.test(String(err))) {
        runs.delete(appDir);
        errors.set(appDir, { doc: synthError(err), retry: startDeploy });
      }
      render();
    }
  }

  function onPublish() {
    if (effMode() === "create" && !(state.keys && state.keys.github)) { state.hint = TEXT.needGithub; state.folds.more = true; state.focus = "cloud-code-create"; render(); return; }
    if (effMode() === "existing" && !state.repo.trim()) { state.hint = TEXT.needRepo; state.folds.more = true; state.focus = "cloud-repo"; render(); return; }
    state.hint = null;
    startDeploy();
  }

  function onEvent(ev) {
    const p = (ev && ev.payload) || {};
    const d = p.appDir;
    if (!d) return;
    if (p.kind === "narration") {
      let run = runs.get(d);
      if (!run) { run = newRun(); runs.set(d, run); }
      const line = String(p.line == null ? "" : p.line).replace(/^npdev:\s*/, "");
      run.lines.push(line);
      if (run.lines.length > 400) run.lines.shift();
      applyLine(run, line);
      if (visible() && d === state.appDir) {
        if (byId("cloud-run-steps")) paintRun(); else render();
      }
    } else if (p.kind === "done") {
      const run = runs.get(d);
      const doc = p.result && typeof p.result === "object" ? p.result : synthError("no answer");
      if (run) finishSteps(run, doc.ok === true);
      runs.delete(d);
      if (doc.ok === true) {
        results.set(d, doc);
        errors.delete(d);
        statuses.set(d, { ok: true, action: "status", deployed: true, recordedStatus: doc.status || (doc.healthy ? "live" : "unhealthy"), url: doc.url });
        announce(t(TEXT.runDone), true);
      } else {
        errors.set(d, { doc, retry: startDeploy });
      }
      if (visible() && d === state.appDir) render();
    }
  }

  function announce(text, force) {
    const now = Date.now();
    if (!force && now - lastAnnounce < ANNOUNCE_MS) return;
    lastAnnounce = now;
    const a = byId("cloud-announce");
    if (a) a.textContent = text;
  }

  function paintRun() {
    const run = runs.get(state.appDir);
    const ul = byId("cloud-run-steps");
    if (!run || !ul) return;
    let current = null;
    for (const id of STEP_IDS) {
      const li = ul.querySelector(`[data-step="${id}"]`);
      const s = run.steps[id];
      if (!li) continue;
      li.setAttribute("data-status", s.status);
      li.querySelector(".mark").textContent = MARK[s.status];
      li.querySelector(".detail").textContent = s.detail ? t(TEXT.already) : "";
      li.querySelector(".np-sr-only").textContent = t(TEXT.stateWord[s.status]);
      if (s.status === "running") current = id;
    }
    const note = byId("cloud-run-note");
    if (note) note.textContent = run.note || "";
    const log = byId("cloud-run-log");
    if (log) log.textContent = run.lines.join("\n");
    const now = byId("cloud-run-now");
    if (now) now.textContent = current ? t(TEXT.stepName[current]) : t(TEXT.runTitle);
    if (current) announce(t(TEXT.stepName[current]), false);
  }

  // ---------------------------------------------------------------------------------------------- the other actions
  async function doAction(action) {
    const appDir = state.appDir;
    state.notice = null; state.busy = action; render();
    const doc = await runCli({ action });
    state.busy = null;
    if (doc.ok === false) { setTransient(doc, () => doAction(action)); render(); return; }
    statuses.set(appDir, Object.assign({}, statuses.get(appDir), { recordedStatus: doc.status || (action === "suspend" ? "suspended" : "live") }));
    state.notice = { tone: "ok", text: action === "suspend" ? TEXT.nPaused : TEXT.nResumed };
    render();
  }

  async function checkAgain() {
    const appDir = state.appDir;
    state.busy = "check"; state.notice = null; render();
    const doc = await runCli({ action: "status" });
    state.busy = null;
    if (doc.ok === false) { setTransient(doc, checkAgain); render(); return; }
    statuses.set(appDir, doc);
    if (doc.deployed && doc.recordedStatus === "unhealthy") state.notice = { tone: "warn", text: TEXT.nStillStarting };
    render();
  }

  async function openDelete() {
    state.busy = "delete"; render();
    const doc = await runCli({ action: "destroy" });
    state.busy = null;
    const e = doc.error || {};
    if (doc.ok === false && e.code === "NAME_MISMATCH" && e.details && e.details.plan) { render(); showDeleteDialog(e.details.plan); return; }
    if (doc.ok === true) { await afterDestroy(doc); return; }
    setTransient(doc, openDelete);
    render();
  }

  async function afterDestroy(doc) {
    const appDir = state.appDir;
    closeDialog();
    results.delete(appDir);
    statuses.set(appDir, { ok: true, action: "status", deployed: false });
    const bad = Array.isArray(doc.results) ? doc.results.filter((r) => r && r.ok === false) : [];
    if (doc.status === "partial" || bad.length) {
      state.notice = { tone: "warn", text: TEXT.nPartial, failed: bad };
    } else {
      state.notice = { tone: "ok", text: TEXT.nDeleted };
    }
    const notice = state.notice;
    await loadData();
    state.notice = notice;
    render();
  }

  function flash(text) {
    const f = byId("cloud-flash");
    if (!f) return;
    f.textContent = text;
    clearTimeout(flashTimer);
    flashTimer = setTimeout(() => { const g = byId("cloud-flash"); if (g) g.textContent = ""; }, 2500);
  }

  async function copy(text) {
    try { await navigator.clipboard.writeText(text); flash(t(TEXT.copied)); } catch (e) { flash(t(TEXT.copyFailed)); }
  }

  async function openGuide() {
    try {
      if (typeof guideById === "function" && typeof showGuide === "function") {
        if (!guideById("render-neon") && typeof hostingState !== "undefined" && state.appDir) {
          hostingState.targets = await invoke("host_targets", { appDir: state.appDir });
        }
        if (guideById("render-neon")) { showGuide("render-neon"); return; }
      }
    } catch (e) { /* the Share screen holds the same guides */ }
    go("hosting");
  }

  // ---------------------------------------------------------------------------------------------- the delete dialog
  function dialog() {
    let d = byId("cloud-delete-dialog");
    if (!d) {
      d = el("dialog", { id: "cloud-delete-dialog", class: "cloud-dialog", translate: "no", "aria-labelledby": "cloud-del-title" });
      d.addEventListener("cancel", () => { deleting = null; });
      const screen = byId("screen-cloud");
      (screen || document.body).append(d);
    }
    return d;
  }

  function closeDialog() {
    const d = byId("cloud-delete-dialog");
    deleting = null;
    if (d && d.open) d.close();
  }

  function showDeleteDialog(plan) {
    deleting = { plan, busy: false, error: null };
    paintDialog();
    const d = dialog();
    if (typeof d.showModal === "function") { if (!d.open) d.showModal(); } else d.setAttribute("open", "");
    const input = byId("cloud-del-name");
    if (input) input.focus();
  }

  function paintDialog() {
    const d = dialog();
    if (!deleting) return;
    const plan = deleting.plan;
    const name = String(plan.appName || state.name);
    const items = Array.isArray(plan.items) ? plan.items : [];
    d.textContent = "";
    const input = el("input", { type: "text", id: "cloud-del-name", autocomplete: "off", spellcheck: "false", "aria-label": fmt(TEXT.delType, { name }) });
    const goBtn = el("button", { type: "button", id: "cloud-del-go", class: "destructive", text: t(TEXT.delGo) });
    goBtn.disabled = true;
    const sync = () => { goBtn.disabled = deleting.busy || input.value.trim() !== name; };
    input.addEventListener("input", sync);
    goBtn.addEventListener("click", async () => {
      if (input.value.trim() !== name) return;
      deleting.busy = true; deleting.error = null; goBtn.disabled = true; goBtn.textContent = t(TEXT.delBusy);
      const doc = await runCli({ action: "destroy", confirmName: name });
      if (doc.ok === true) { await afterDestroy(doc); return; }
      deleting.busy = false;
      deleting.error = doc;
      const typed = input.value;
      paintDialog();
      byId("cloud-del-name").value = typed;
      byId("cloud-del-name").dispatchEvent(new Event("input"));
    });
    d.append(
      el("h2", { id: "cloud-del-title", text: t(TEXT.delTitle) }),
      el("p", { text: fmt(TEXT.delIntro, { name }) }),
      el("ul", { class: "cloud-delitems" }, items.map((it) => el("li", null,
        el("strong", { text: TEXT.kind[it.kind] ? t(TEXT.kind[it.kind]) : String(it.kind) }),
        el("span", { class: "cloud-muted", text: TEXT.kindWarn[it.kind] ? t(TEXT.kindWarn[it.kind]) : String(it.warning || "") })))),
      el("p", { class: "cloud-muted", text: t(TEXT.delSafe) }),
      el("label", { class: "cloud-deltype" }, el("span", { text: fmt(TEXT.delType, { name }) }), input),
      ...(deleting.error ? [el("p", { class: "cloud-msg bad", role: "alert", text: describe(deleting.error).text })] : []),
      el("div", { class: "cloud-row" }, el("button", { type: "button", id: "cloud-del-cancel", text: t(TEXT.cancel), onclick: closeDialog }), goBtn));
  }

  // ---------------------------------------------------------------------------------------------- explaining an error
  function describe(doc) {
    const e = (doc && doc.error) || {};
    const def = ERR[e.code];
    if (!def) {
      return { title: t(TEXT.errGeneric), text: e.message || "", fix: e.code === "MANAGER_ERROR" ? "" : e.fix || "", action: { kind: "retry" }, doc };
    }
    const r = def(e.details || {}, e);
    return { title: fmt(r.title, r.p), text: fmt(r.text, r.p), fix: "", action: r.action, doc };
  }

  function actionButton(action) {
    const a = action || { kind: "retry" };
    const labels = {
      retry: t(TEXT.tryAgain), addKey: fmt(TEXT.addKeyMain, pp(a.provider || "render")), replaceKey: fmt(TEXT.replaceKeyMain, pp(a.provider || "render")),
      share: t(TEXT.openShare), build: t(TEXT.openRun), options: t(TEXT.reviewOptions), refresh: t(TEXT.checkAgain),
      delete: t(TEXT.clearRecord), guide: t(TEXT.openGuide),
    };
    return mainBtn(labels[a.kind] || t(TEXT.tryAgain), () => runAction(a));
  }

  function runAction(a) {
    const e = curErr();
    switch (a.kind) {
      case "addKey": case "replaceKey": dismiss(); openKey(a.provider, true); break;
      case "share": dismiss(); render(); go("hosting"); break;
      case "build": dismiss(); render(); go("run"); break;
      case "options": dismiss(); state.folds.more = true; render(); break;
      case "refresh": dismiss(); loadData(); break;
      case "delete": dismiss(); openDelete(); break;
      case "guide": openGuide(); break;
      default: { dismiss(); if (a.pre) a.pre(); if (e && e.retry) e.retry(); else refresh(); }
    }
  }

  function providerExtras(d) {
    const out = el("div", { class: "cloud-extras" });
    const undone = Array.isArray(d.undone) ? d.undone : [];
    const kindName = (k) => (TEXT.kindShort[k] ? t(TEXT.kindShort[k]) : String(k));
    const okKinds = undone.filter((u) => u && u.ok).map((u) => kindName(u.kind));
    if (okKinds.length) out.append(el("p", { text: fmt(TEXT.undone, { list: okKinds.join(", ") }) }));
    const left = Array.isArray(d.leftBehind) ? d.leftBehind : [];
    if (left.length) {
      out.append(el("p", { text: t(TEXT.leftBehind) }), el("ul", null, left.map((k) => {
        const u = undone.find((x) => x && x.kind === k);
        return el("li", { text: kindName(k) + (u && u.by_hand ? " — " + String(u.by_hand) : u && u.reason ? " — " + String(u.reason) : "") });
      })));
    }
    return out.childNodes.length ? out : null;
  }

  // ---------------------------------------------------------------------------------------------- the cards
  function card(kind, title, ...kids) {
    return el("div", { class: "cloud-card", "data-card": kind }, el("h2", { text: title }), ...kids);
  }

  function mainBtn(label, onclick, disabled) {
    const b = el("button", { type: "button", class: "primary cloud-main", id: "cloud-main", text: label, onclick });
    if (disabled) { b.disabled = true; b.setAttribute("aria-disabled", "true"); }
    return b;
  }

  const ownerWorkspaces = (doc) => {
    const e = (doc && doc.error) || {};
    return e.code === "NEEDS_OWNER" && e.details && Array.isArray(e.details.workspaces) && e.details.workspaces.length ? e.details.workspaces : null;
  };

  function cardKind() {
    const d = state.appDir;
    if (!d) return state.name ? "notBuilt" : "noApp";
    if (isRunning(d)) return "running";
    const sticky = errors.get(d);
    if (sticky) return ownerWorkspaces(sticky.doc) ? "owner" : "error";
    if (state.transient) return "error";
    if (!state.keys) return "loading";
    const bothKeys = state.keys.render && state.keys.neon;
    const st = statuses.get(d);
    if (bothKeys && st && st.deployed && st.recordedStatus !== "destroyed") {
      return st.recordedStatus === "partial" || st.recordedStatus === "failed" ? "unfinished" : "online";
    }
    return bothKeys ? "ready" : "keys";
  }

  function moreFold(opts) {
    const kids = [];
    if (opts.code) kids.push(codeChoice(), planBlock());
    if (opts.pause) {
      const paused = opts.pause === "resume";
      kids.push(el("div", { class: "cloud-act" },
        el("button", { type: "button", id: "cloud-pause", text: t(paused ? TEXT.resume : TEXT.pause), onclick: () => doAction(paused ? "resume" : "suspend") }),
        paused ? null : el("span", { class: "cloud-muted", text: t(TEXT.pauseHint) })));
    }
    if (opts.del) {
      kids.push(el("div", { class: "cloud-act" },
        el("button", { type: "button", id: "cloud-delete", class: "destructive", text: t(TEXT.deleteButton), onclick: openDelete }),
        el("span", { class: "cloud-muted", text: t(TEXT.deleteHint) })));
    }
    kids.push(fold("keys", t(TEXT.keysFold), keyRows(PROVIDERS, true)));
    return fold("more", t(TEXT.moreSummary), ...kids);
  }

  const CARDS = {
    noApp: () => card("noApp", t(TEXT.noAppTitle), el("p", { text: t(TEXT.noAppText) }), mainBtn(t(TEXT.noAppButton), () => go("apps"))),
    notBuilt: () => card("notBuilt", t(TEXT.notBuiltTitle), el("p", { text: fmt(TEXT.notBuiltText, { name: state.name }) }), mainBtn(t(TEXT.notBuiltButton), () => go("run"))),
    loading: () => card("loading", t(TEXT.loading), el("span", { class: "cloud-spinner", "aria-hidden": "true" })),

    keys: () => {
      const missing = ["render", "neon"].find((p) => !state.keys[p]);
      return card("keys", t(TEXT.keysTitle), el("p", { text: t(TEXT.keysText) }), keyRows(PROVIDERS, false),
        mainBtn(fmt(TEXT.addKeyMain, pp(missing)), () => openKey(missing, false)));
    },

    ready: () => card("ready", t(TEXT.readyTitle), el("p", { text: fmt(TEXT.readyText, { name: state.name }) }),
      mainBtn(t(state.busy ? TEXT.working : TEXT.publish), onPublish, !!state.busy), moreFold({ code: true })),

    unfinished: () => card("unfinished", t(TEXT.unfinishedTitle), el("p", { text: t(TEXT.unfinishedText) }),
      mainBtn(t(TEXT.publishAgain), onPublish), moreFold({ code: true, del: true })),

    running: () => {
      const run = runs.get(state.appDir);
      const list = el("ol", { class: "cloud-steps", id: "cloud-run-steps" }, STEP_IDS.map((id) => el("li", { class: "cloud-step", "data-step": id, "data-status": run.steps[id].status },
        el("span", { class: "mark", "aria-hidden": "true", text: MARK[run.steps[id].status] }),
        el("span", { class: "name", text: t(TEXT.stepName[id]) }),
        el("span", { class: "detail cloud-muted" }),
        el("span", { class: "np-sr-only" }))));
      const c = card("running", t(TEXT.runTitle),
        el("p", { class: "cloud-runhead" }, el("span", { class: "cloud-spinner", "aria-hidden": "true" }), el("span", { id: "cloud-run-now" })),
        el("p", { text: t(TEXT.runText) }), list, el("p", { class: "cloud-muted", id: "cloud-run-note" }),
        fold("log", t(TEXT.logSummary), el("pre", { id: "cloud-run-log", class: "cloud-log", translate: "no" })),
        mainBtn(t(TEXT.publishing), () => {}, true));
      return c;
    },

    online: () => {
      const st = statuses.get(state.appDir) || {};
      const paused = st.recordedStatus === "suspended" || (st.render && st.render.suspended === "suspended");
      const starting = !paused && st.recordedStatus === "unhealthy";
      const c = card("online", t(paused ? TEXT.pausedTitle : starting ? TEXT.startingTitle : TEXT.onlineTitle));
      if (paused) c.append(el("p", { text: t(TEXT.pausedText) }));
      if (starting) c.append(el("p", { text: t(TEXT.startingText) }));
      if (st.url) c.append(el("p", { class: "cloud-url", translate: "no", id: "cloud-url", text: st.url }));
      const main = paused ? mainBtn(t(state.busy ? TEXT.working : TEXT.resume), () => doAction("resume"), !!state.busy)
        : starting ? mainBtn(t(state.busy ? TEXT.working : TEXT.checkAgain), checkAgain, !!state.busy)
          : mainBtn(t(TEXT.open), () => st.url && openUrl(st.url));
      c.append(el("div", { class: "cloud-row" }, main,
        st.url ? el("button", { type: "button", id: "cloud-copy", text: t(TEXT.copyAddress), onclick: () => copy(st.url) }) : null,
        el("span", { id: "cloud-flash", class: "cloud-muted", role: "status" })));
      const res = results.get(state.appDir);
      const keysFile = (res && res.keysFile) || state.appDir + (/\\/.test(state.appDir) ? "\\secrets\\" : "/secrets/") + "host-cloud-keys.env";
      c.append(el("p", { class: "cloud-login" }, t(TEXT.loginLine), " ",
        el("button", { type: "button", id: "cloud-showpath", class: "cloud-link", text: t(TEXT.showWhere), "aria-expanded": state.showPath ? "true" : "false",
          onclick: () => { state.showPath = !state.showPath; state.focus = "cloud-showpath"; render(); } })));
      if (state.showPath) {
        c.append(el("p", { class: "cloud-path" }, el("code", { translate: "no", text: keysFile }), " ",
          el("button", { type: "button", text: t(TEXT.copyPath), onclick: () => copy(keysFile) })));
      }
      c.append(moreFold({ pause: paused ? null : "suspend", del: true }));
      return c;
    },

    owner: () => {
      const e = errors.get(state.appDir);
      const list = ownerWorkspaces(e.doc);
      if (!state.workspace || !list.some((w) => w.id === state.workspace)) state.workspace = list[0].id;
      const group = el("fieldset", { class: "cloud-code" }, el("legend", { class: "np-sr-only", text: t(TEXT.ownerTitle) }),
        list.map((w) => {
          const r = el("input", { type: "radio", name: "cloud-owner", value: w.id, onchange: () => { state.workspace = w.id; } });
          r.checked = w.id === state.workspace;
          return el("label", { class: "cloud-opt" }, r, " ", w.name || w.id);
        }));
      return card("owner", t(TEXT.ownerTitle), el("p", { text: t(TEXT.ownerText) }), group,
        mainBtn(t(TEXT.continue), () => { dismiss(); startDeploy(); }));
    },

    error: () => {
      const e = curErr();
      const info = describe(e.doc);
      const err = (e.doc && e.doc.error) || {};
      const c = card("error", info.title, el("p", { class: "cloud-errtext", text: info.text }));
      if (info.fix) c.append(el("p", { class: "cloud-muted", text: info.fix }));
      if (err.code === "PROVIDER_ERROR") { const x = providerExtras(err.details || {}); if (x) c.append(x); }
      c.append(el("div", { class: "cloud-row" }, actionButton(info.action),
        el("button", { type: "button", id: "cloud-err-close", text: t(TEXT.close), onclick: () => { dismiss(); render(); } })));
      const raw = [`code: ${err.code || ""}`, `message: ${err.message || ""}`, `fix: ${err.fix || ""}`, `details: ${JSON.stringify(err.details || {}, null, 1)}`].join("\n");
      c.append(fold("errdetails", t(TEXT.details), el("pre", { class: "cloud-log", translate: "no", text: raw })));
      return c;
    },
  };

  function render() {
    const root = byId("cloud-root");
    if (!root) return;
    const title = byId("cloud-title");
    if (title) title.textContent = t(TEXT.title);
    const lead = byId("cloud-lead");
    if (lead) lead.textContent = t(TEXT.lead);
    root.textContent = "";
    if (state.notice) {
      const failed = Array.isArray(state.notice.failed) ? state.notice.failed : [];
      const lines = failed.map((r) => `${t(TEXT.kindShort[r.kind] || L(String(r.kind), String(r.kind)))}: ${r.by_hand ? t(TEXT.nByHand) + " " + r.by_hand : r.reason || ""}`);
      root.append(el("div", { class: "cloud-notice " + (state.notice.tone || "ok"), role: "status" },
        el("p", { text: tx(state.notice.text) }),
        lines.length ? el("ul", null, lines.map((l) => el("li", { text: l }))) : null));
    }
    root.append(CARDS[cardKind()]());
    root.append(fold("how", t(TEXT.howSummary),
      el("ul", null, [TEXT.howFree, TEXT.howSleep, TEXT.howOpen, TEXT.howKeys].map((x) => el("li", { text: t(x) })))));
    root.append(el("p", { class: "cloud-quiet" }, el("button", { type: "button", id: "cloud-guide", class: "cloud-link", text: t(TEXT.guideLink), onclick: openGuide })));
    if (cardKind() === "running") paintRun();
    if (state.focus) { const f = byId(state.focus); state.focus = null; if (f) f.focus(); }
  }

  window.__npdevRefreshCloud = refresh;
  listen("cloud-event", onEvent).catch(() => {});
  document.addEventListener("npdev:lang-changed", () => {
    const a = byId("cloud-announce");
    if (a) a.textContent = ""; // what was announced in the old language is not repeated in the new one
    if (byId("cloud-root")) render();
    if (deleting) paintDialog();
  });
  document.addEventListener("npdev:app-selected", () => { if (visible()) refresh(); });
})();
