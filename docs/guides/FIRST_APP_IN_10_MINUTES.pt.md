<!-- Gerado por `scripts/docs/generate_manager_guides.py` a partir de `docs/content/manager-guides.yml`, `NPDevManager/ui/navigation.json` e `NPDevManager/ui/help-glossary.json`. Edite esses, não este arquivo. -->

# Seu primeiro app em 10 minutos

*[English](FIRST_APP_IN_10_MINUTES.md)*

Uns dez minutos da sua atenção. Os downloads e a primeira compilação podem fazer você esperar mais
numa conexão lenta (até uma hora no pior caso); o Manager mostra o progresso o tempo todo, então dá
para fazer outra coisa enquanto isso.

Você precisa de: Windows 10 ou 11 (64 bits) ou Linux de 64 bits com interface gráfica, **5 GB livres**
no disco, e internet. Você **não** precisa de Java, Python nem de nenhuma ferramenta de programação:
o Manager traz as suas.

## 1. Instale o Manager

Baixe um arquivo da [versão mais recente](https://github.com/MarceloGiazzon/NPDevGeneral/releases/latest):
no Windows, o que termina em `_x64-setup.exe`; no Linux, o que termina em `_amd64.AppImage`. Abra-o.

O Windows provavelmente vai dizer **"O Windows protegeu o computador"**: o Manager ainda não tem
assinatura digital. Clique em *Mais informações* e depois em *Executar assim mesmo*. No Linux, marque
o AppImage como executável (botão direito › Propriedades) e dê um duplo clique.

## 2. Escolha o idioma

O Manager abre em **Preparar**. O seletor de idioma fica no canto superior direito; escolha
**Português**. A janela muda na hora; algumas mensagens técnicas continuam em inglês.

## 3. Instale o que falta

Abra **Preparar › Instalar o que falta**. Um passo que já está pronto avisa que está; um passo que falta mostra um
botão. Aperte os botões **na ordem**, esperando cada um terminar:

1. **Instalar o Java para o NPDev**: o Java (JDK 17), cerca de 180 MB.
2. **Instalar o Python para o NPDev**: só se o computador não tiver nenhum.
3. **Instalar o NPDev**: baixa a versão mais nova e a prepara. Costuma levar alguns minutos, às vezes
   uns quinze.

Não sabe o que é algum deles? Veja a tabela em [O NPDev Manager, em palavras simples](MANAGER_GUIDE.pt.md).

## 4. Verifique o computador

Abra **Preparar › Verificar o computador** e aperte **Verificar de novo**. Quando aparecer **Este computador está pronto
para criar apps**, acabou. Se faltar algo, a tela diz o quê, e cada linha em **Detalhes** tem uma marca:

- **✓** tudo certo;
- **!** opcional, normalmente pode ignorar (um **!** ao lado de Docker ou git é esperado);
- **✗** precisa ser resolvido antes; o botão **Corrigir** leva você ao passo certo.

Quando não sobrar nenhum **✗**, o computador está pronto. Você nunca mais precisa repetir os passos 3 e 4.

## 5. Crie o seu app

Abra **Meus apps › Todos os apps**. Em **Novo app**:

- **Começar a partir de**: **Básico**, um app pequeno de clientes e pedidos, ou um dos apps prontos (agendamentos,
  serviços em campo, pequena loja);
- **Nome**: um nome curto com letras, números e hífens, como `minha-loja`;
- **Pasta**: onde guardá-lo, por exemplo a sua pasta Documentos (o botão ao lado ajuda a escolher);
- **Banco de dados**: deixe **H2Local**. Não precisa instalar nada e guarda os seus dados.

Aperte **Criar**. O NPDev escreve um primeiro modelo (`model.json`), que já funciona, numa pasta nova. Esse
arquivo é o seu app.

## 6. Inicie o app

Aperte **Iniciar agora**, que aparece ao lado de **Criar**. Depois, abra o seu app em **Meus apps › Todos os apps**
e aperte **▶ Iniciar o app** em **Meus apps › Iniciar e parar**.

A primeira vez constrói a aplicação inteira, então leva alguns minutos; uma linha abaixo dos botões mostra
em qual passo está. Termina quando a tela diz que o seu app **está rodando**.

## 7. Abra e entre

Aperte **Abrir no navegador**. O seu app abre nas telas dele, já com você dentro: o Manager entrega à
página a chave do app, então não há nada para copiar ou colar. Um app criado a partir de um app pronto pede
usuário e senha: aperte **Mostrar o arquivo** para ver os primeiros.

Pronto: uma aplicação funcionando, com banco de dados, telas para listar e editar os seus dados, e login.

## 8. Mude alguma coisa

Deixe o app rodando. Abra o `model.json` na pasta do seu app, acrescente um campo a um dos
conceitos (Cliente, Pedido...), e salve. **Meus apps › Iniciar e parar** percebe a mudança e a aplica em segundos (ou cerca de
um minuto quando precisa recompilar); atualize o navegador para ver. Se você salvar um erro, o log diz exatamente onde, e o app continua
rodando na última versão que funcionava.

Prefere descrever a mudança com palavras? Use **Meus apps › Usar IA do navegador**: leve o seu pedido a qualquer IA de chat
que você já usa, sem chave para configurar. (Ou configure uma chave de IA em **Configurações › IA** e use
**Meus apps › Usar IA com chave de API**.)

## Próximos passos

- **Atividade**: todos os apps deste computador, num relance.
- **Meus apps › Compartilhar**: dê ao seu app um endereço que outras pessoas possam abrir.
- **Meus apps › Publicar na nuvem**: coloque-o na internet no Render e no Neon, sem sair desta janela, nos planos gratuitos.
- [O NPDev Manager, em palavras simples](MANAGER_GUIDE.pt.md): o que significa cada lugar e cada palavra do Manager.
