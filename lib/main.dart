import 'dart:async';
import 'dart:convert';
import 'dart:io';
import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:http/http.dart' as http;
import 'package:shared_preferences/shared_preferences.dart';

typedef JsonMap = Map<String, dynamic>;

void main() {
  runApp(const AssistenteApp());
}

class AssistenteApp extends StatelessWidget {
  const AssistenteApp({super.key});

  @override
  Widget build(BuildContext context) {
    return MaterialApp(
      title: 'Braço Direito',
      debugShowCheckedModeBanner: false,
      theme: ThemeData(
        colorSchemeSeed: Colors.indigo,
        brightness: Brightness.dark,
        useMaterial3: true,
      ),
      home: const AssistenteHomePage(),
    );
  }
}

class AssistenteHomePage extends StatefulWidget {
  const AssistenteHomePage({super.key});

  @override
  State<AssistenteHomePage> createState() => _AssistenteHomePageState();
}

class _AssistenteHomePageState extends State<AssistenteHomePage>
    with WidgetsBindingObserver {
  static const _channel = MethodChannel('com.meuassistente/core');
  static const _prefApiKey = 'gemini_api_key';
  static const _prefModelo = 'gemini_modelo';
  static const _prefAutoVoz = 'auto_executar_voz';
  static const _prefFalarResposta = 'falar_resposta';
  static const _modeloRapido = 'gemini-3.5-flash-lite';
  static const _modeloInteligente = 'gemini-3.5-flash';
  static const _maxPassos = 15;
  static const _maxTentativasApi = 4;

  final _apiKeyController = TextEditingController();
  final _modeloController = TextEditingController(text: _modeloRapido);
  final _comandoController = TextEditingController();

  bool _acessibilidadeAtiva = false;
  String _statusShizuku = 'DESCONHECIDO';
  bool _executando = false;
  bool _ouvindoVoz = false;
  bool _reparandoAcessibilidade = false;
  bool _cancelarSolicitado = false;
  bool _ocultarChave = true;
  bool _autoExecutarVoz = true;
  bool _falarResposta = true;
  String _ultimaResposta = '';
  final List<String> _logs = [];

  // Estado do Guardião (auto-update)
  String _versaoAtual = '...';
  int _codigoAtual = 0;
  bool _autoUpdateAtivo = true;
  String _ultimoStatusGuardiao = '';
  String _versaoBloqueada = '';
  bool _checandoUpdate = false;
  bool _instalandoUpdate = false;
  String? _versaoRemotaDisponivel;
  int? _codigoRemotoDisponivel;

  @override
  void initState() {
    super.initState();
    WidgetsBinding.instance.addObserver(this);
    _channel.setMethodCallHandler(_tratarChamadaNativa);
    _inicializar();
  }

  Future<void> _inicializar() async {
    await _carregarPreferencias();

    // Confirma para o Guardião que Flutter + Dart iniciaram sem crash
    final modoSaude =
        await _channel.invokeMethod<bool>('ehChecagemSaude') ?? false;
    await _channel.invokeMethod<bool>('confirmarSaudeVersao');

    await _atualizarStatus();
    await _carregarStatusGuardiao();
    if (_autoUpdateAtivo) {
      await _channel.invokeMethod('configurarAutoUpdate', {'ativo': true});
    }

    if (!_acessibilidadeAtiva && _statusShizuku == 'PERMITIDO') {
      await _garantirAcessibilidade();
    }

    // Marca pronto SEMPRE, inclusive após abertura automática do Guardião
    await _channel.invokeMethod('marcarPronto');

    final consumiuRapido = await _verificarComandoRapidoPendente();
    if (consumiuRapido) return;

    if (modoSaude) return;

    // Limpa eventual notificação presa de execução anterior sem tarefa ativa
    if (!_executando) {
      await _channel.invokeMethod('pararServico');
    }

    await _channel.invokeMethod('pedirNotificacao');
    await Future.delayed(const Duration(milliseconds: 350));
    final gatilho =
        await _channel.invokeMethod<bool>('consumirGatilhoVoz') ?? false;
    if (gatilho && mounted) {
      await _ouvirVoz(forcarExecucao: true);
    }
  }

  Future<bool> _verificarComandoRapidoPendente() async {
    if (_executando) return false;
    final rapido = await _channel.invokeMapMethod<String, dynamic>(
      'consumirComandoRapido',
    );
    final cmdRapido = (rapido?['comando'] ?? '').toString().trim();
    final minimizar = rapido?['minimizar'] == true;
    if (cmdRapido.isEmpty || !mounted) return false;
    if (minimizar) {
      await _channel.invokeMethod('minimizarApp');
      await Future.delayed(const Duration(milliseconds: 550));
    }
    await _executarComandoRapido(cmdRapido);
    return true;
  }

  Future<dynamic> _tratarChamadaNativa(MethodCall call) async {
    if (call.method == 'dispararVoz') {
      await Future.delayed(const Duration(milliseconds: 250));
      if (mounted) {
        await _ouvirVoz(forcarExecucao: true);
      }
    } else if (call.method == 'executarComandoRapido') {
      final comando = (call.arguments ?? '').toString().trim();
      if (comando.isNotEmpty && mounted) {
        await Future.delayed(const Duration(milliseconds: 350));
        await _executarComandoRapido(comando);
      }
    }
  }

  Future<void> _executarComandoRapido(String comando) async {
    if (_executando) {
      _log('Já existe um comando em andamento.');
      return;
    }
    if (mounted) {
      setState(() {
        _comandoController.text = comando;
      });
    } else {
      _comandoController.text = comando;
    }
    _log('Atalho rápido: "$comando"');
    await _executarObjetivo();
  }

  Future<void> _abrirConfigAssistente() async {
    try {
      final ok =
          await _channel.invokeMethod<bool>('abrirConfigAssistente') ?? false;
      if (!ok) {
        _log(
          'Abra Configurações > Apps > Apps padrão > Assistente digital e escolha Braço Direito.',
        );
      }
    } catch (e) {
      _log('Erro ao abrir ajustes de assistente: $e');
    }
  }

  @override
  void dispose() {
    _channel.setMethodCallHandler(null);
    WidgetsBinding.instance.removeObserver(this);
    _apiKeyController.dispose();
    _modeloController.dispose();
    _comandoController.dispose();
    super.dispose();
  }

  @override
  void didChangeAppLifecycleState(AppLifecycleState state) {
    if (state == AppLifecycleState.resumed) {
      _atualizarStatus();
      _carregarStatusGuardiao();
      _verificarComandoRapidoPendente();
    }
  }

  void _log(String texto) {
    final agora = DateTime.now();
    final hora =
        '${agora.hour.toString().padLeft(2, '0')}:'
        '${agora.minute.toString().padLeft(2, '0')}:'
        '${agora.second.toString().padLeft(2, '0')}';
    if (!mounted) return;
    setState(() {
      _logs.insert(0, '[$hora] $texto');
    });
  }

  Future<void> _falar(String texto) async {
    if (texto.trim().isEmpty) return;
    try {
      await _channel.invokeMethod('falar', {'texto': texto.trim()});
    } catch (_) {}
  }

  Future<void> _carregarStatusGuardiao() async {
    try {
      final res = await _channel.invokeMapMethod<String, dynamic>(
        'statusGuardiao',
      );
      if (!mounted || res == null) return;
      setState(() {
        _versaoAtual = (res['versaoAtual'] ?? '...').toString();
        _codigoAtual = (res['codigoAtual'] as num?)?.toInt() ?? 0;
        _autoUpdateAtivo = res['autoUpdateAtivo'] != false;
        _ultimoStatusGuardiao = (res['ultimoStatus'] ?? '').toString();
        _versaoBloqueada = (res['versaoBloqueada'] ?? '').toString();
      });
    } catch (_) {}
  }

  Future<void> _alternarAutoUpdate(bool ativo) async {
    try {
      await _channel.invokeMethod('configurarAutoUpdate', {'ativo': ativo});
      if (!mounted) return;
      setState(() => _autoUpdateAtivo = ativo);
      _log(
        ativo
            ? 'Guardião agendado (Wi-Fi + tela apagada a cada 6h).'
            : 'Atualização automática em segundo plano desativada.',
      );
    } catch (e) {
      _log('Erro ao configurar Guardião: $e');
    }
  }

  Future<void> _verificarAtualizacao() async {
    if (_checandoUpdate || _instalandoUpdate) return;
    setState(() => _checandoUpdate = true);
    _log('Guardião: consultando GitHub Releases...');
    try {
      final res = await _channel.invokeMapMethod<String, dynamic>(
        'verificarAtualizacao',
      );
      if (!mounted || res == null) return;

      if (res['ok'] != true) {
        _log('Guardião: ${res['erro'] ?? 'falha ao consultar'}');
        return;
      }

      if (res['bloqueada'] == true) {
        _log(
          'Guardião: v${res['versaoRemota']} está bloqueada por rollback anterior.',
        );
        return;
      }

      if (res['temAtualizacao'] == true) {
        final vRemota = (res['versaoRemota'] ?? '').toString();
        final cRemoto = (res['codigoRemoto'] as num?)?.toInt() ?? 0;
        setState(() {
          _versaoRemotaDisponivel = vRemota;
          _codigoRemotoDisponivel = cRemoto;
        });
        _log('Nova versão disponível: v$vRemota (build $cRemoto).');
      } else {
        setState(() {
          _versaoRemotaDisponivel = null;
          _codigoRemotoDisponivel = null;
        });
        _log('App atualizado: v${res['versaoAtual']} (build ${res['codigoAtual']}).');
      }
    } catch (e) {
      _log('Erro ao verificar atualização: $e');
    } finally {
      if (mounted) {
        setState(() => _checandoUpdate = false);
      }
    }
  }

  Future<void> _instalarAtualizacao() async {
    if (_instalandoUpdate || _executando) return;
    if (_statusShizuku != 'PERMITIDO') {
      _log('Guardião: autorize o Shizuku antes de instalar.');
      return;
    }

    setState(() => _instalandoUpdate = true);
    _log('Guardião: fazendo backup, baixando APK e iniciando instalação via Shizuku...');
    try {
      final res = await _channel.invokeMapMethod<String, dynamic>(
        'aplicarAtualizacao',
      );
      if (!mounted || res == null) return;
      _log('Guardião: ${res['mensagem'] ?? 'sem resposta'}');
      await _carregarStatusGuardiao();
    } catch (e) {
      _log('Erro ao instalar atualização: $e');
    } finally {
      if (mounted) {
        setState(() => _instalandoUpdate = false);
      }
    }
  }

  Future<void> _carregarPreferencias() async {
    final prefs = await SharedPreferences.getInstance();
    var modeloSalvo = prefs.getString(_prefModelo) ?? _modeloRapido;
    if (modeloSalvo == 'gemini-2.5-flash' || modeloSalvo.trim().isEmpty) {
      modeloSalvo = _modeloRapido;
    }
    if (!mounted) return;
    setState(() {
      _apiKeyController.text = prefs.getString(_prefApiKey) ?? '';
      _modeloController.text = modeloSalvo;
      _autoExecutarVoz = prefs.getBool(_prefAutoVoz) ?? true;
      _falarResposta = prefs.getBool(_prefFalarResposta) ?? true;
    });
  }

  Future<void> _salvarPreferencias() async {
    final prefs = await SharedPreferences.getInstance();
    await prefs.setString(_prefApiKey, _apiKeyController.text.trim());
    final modelo = _modeloController.text.trim();
    await prefs.setString(
      _prefModelo,
      modelo.isEmpty ? _modeloRapido : modelo,
    );
    await prefs.setBool(_prefAutoVoz, _autoExecutarVoz);
    await prefs.setBool(_prefFalarResposta, _falarResposta);
    _log('Configurações salvas.');
  }

  Future<void> _atualizarStatus() async {
    try {
      final res = await _channel.invokeMapMethod<String, dynamic>(
        'statusServicos',
      );
      if (!mounted || res == null) return;
      setState(() {
        _acessibilidadeAtiva = res['acessibilidade'] == true;
        _statusShizuku = (res['shizuku'] ?? 'DESCONHECIDO').toString();
      });
    } on PlatformException catch (e) {
      _log('Erro ao checar status: ${e.message}');
    }
  }

  Future<bool> _garantirAcessibilidade() async {
    await _atualizarStatus();
    if (_acessibilidadeAtiva) return true;
    if (_statusShizuku != 'PERMITIDO' || _reparandoAcessibilidade) {
      return false;
    }

    _reparandoAcessibilidade = true;
    _log('Acessibilidade desligada. Religando via Shizuku...');
    try {
      final ok =
          await _channel.invokeMethod<bool>('religarAcessibilidade') ?? false;
      await _atualizarStatus();
      if (ok && _acessibilidadeAtiva) {
        _log('Acessibilidade religada automaticamente.');
        return true;
      }
      _log('Não foi possível religar via Shizuku.');
      return false;
    } catch (e) {
      _log('Falha ao religar Acessibilidade: $e');
      return false;
    } finally {
      _reparandoAcessibilidade = false;
    }
  }

  Future<void> _tocarCardAcessibilidade() async {
    if (!_acessibilidadeAtiva && _statusShizuku == 'PERMITIDO') {
      final ok = await _garantirAcessibilidade();
      if (ok) return;
    }
    await _channel.invokeMethod('abrirConfigAcessibilidade');
  }

  Future<void> _pedirShizuku() async {
    try {
      final res = await _channel.invokeMethod<String>('pedirShizuku');
      _log('Shizuku: ${res ?? 'SEM RESPOSTA'}');
      await Future.delayed(const Duration(milliseconds: 600));
      await _atualizarStatus();
    } on PlatformException catch (e) {
      _log('Erro Shizuku: ${e.message}');
    }
  }

  Future<void> _ouvirVoz({bool forcarExecucao = false}) async {
    if (_executando || _ouvindoVoz) return;
    _ouvindoVoz = true;
    try {
      final texto = await _channel.invokeMethod<String>('ouvirVoz') ?? '';
      if (texto.trim().isEmpty) return;
      setState(() {
        _comandoController.text = texto.trim();
      });
      _log('Voz captada: "$texto"');
      if (forcarExecucao || _autoExecutarVoz) {
        await _executarObjetivo();
      }
    } on PlatformException catch (e) {
      _log('Erro voz: ${e.message}');
    } finally {
      _ouvindoVoz = false;
    }
  }

  Future<String> _obterListaAppsCompacta() async {
    try {
      final raw = await _channel.invokeMethod<String>('listarApps') ?? '[]';
      final List<dynamic> lista = jsonDecode(raw);
      final itens = <String>[];
      for (final item in lista) {
        if (item is Map) {
          final nome = (item['nome'] ?? '').toString().trim();
          final pacote = (item['pacote'] ?? '').toString().trim();
          if (nome.isNotEmpty && pacote.isNotEmpty) {
            itens.add('$nome=$pacote');
          }
        }
      }
      itens.sort();
      return itens.take(400).join(', ');
    } catch (_) {
      return '';
    }
  }

  Future<bool> _deveParar() async {
    if (_cancelarSolicitado) return true;
    try {
      final externo =
          await _channel.invokeMethod<bool>('foiCanceladoExterno') ?? false;
      return externo;
    } catch (_) {
      return false;
    }
  }

  Future<bool> _esperarComCancelamento(int milissegundos) async {
    const fatia = 250;
    var decorrido = 0;
    while (decorrido < milissegundos) {
      if (await _deveParar()) return true;
      final restante = milissegundos - decorrido;
      await Future.delayed(
        Duration(milliseconds: restante < fatia ? restante : fatia),
      );
      decorrido += fatia;
    }
    return await _deveParar();
  }

  Future<String> _lerTelaComAutoReparo() async {
    try {
      return await _channel.invokeMethod<String>('lerTela') ?? '{}';
    } on PlatformException catch (e) {
      if (e.code == 'SEM_ACESSIBILIDADE') {
        final religou = await _garantirAcessibilidade();
        if (religou) {
          return await _channel.invokeMethod<String>('lerTela') ?? '{}';
        }
      }
      rethrow;
    }
  }

  Future<JsonMap?> _capturarPrintTela() async {
    try {
      final res = await _channel.invokeMapMethod<String, dynamic>(
        'capturarTela',
      );
      if (res != null && res['ok'] == true) {
        return res;
      }
      _log('Print indisponível: ${res?['erro'] ?? 'sem resposta'}');
      return null;
    } catch (e) {
      _log('Erro ao capturar print: $e');
      return null;
    }
  }

  Future<JsonMap> _perguntarGemini({
    required String apiKey,
    required String modelo,
    required String objetivo,
    required String telaJson,
    required String listaApps,
    required List<String> historico,
    required int passo,
    required bool shizukuAtivo,
    String? imagemBase64,
    int? larguraTela,
    int? alturaTela,
  }) async {
    final uri = Uri.parse(
      'https://generativelanguage.googleapis.com/v1beta/models/$modelo:generateContent?key=$apiKey',
    );

    final blocoShell = shizukuAtivo
        ? '''
9. "shell" -> exige "comando" (executa comando shell Android via Shizuku e devolve a saída no próximo passo).
   Prefira "shell" quando for mais rápido e confiável que clicar na interface. Exemplos úteis:
- Wi-Fi: "svc wifi enable" / "svc wifi disable"
- Dados móveis: "svc data enable" / "svc data disable"
- Bluetooth: "cmd bluetooth_manager enable" / "cmd bluetooth_manager disable"
- Brilho (0 a 255): "settings put system screen_brightness_mode 0 && settings put system screen_brightness 128"
- Volume mídia (0 a 15): "cmd media_session volume --stream 3 --set 8"
- Abrir tela de configuração/URL: "am start -a android.settings.WIFI_SETTINGS" ou "am start -a android.intent.action.VIEW -d 'https://...'"
- Consultar bateria: "dumpsys battery | grep level"
10. "ver_tela" -> captura um print da tela atual e envia a imagem no próximo passo (use quando o JSON da tela estiver vazio, confuso ou com ícones sem texto).
'''
        : '(Shizuku indisponível agora; não use "shell" nem "ver_tela".)';

    final promptSistema = '''
Você é um agente autônomo controlando o celular Android (HyperOS) do próprio usuário.
A cada passo, você recebe o objetivo do usuário, o histórico recente (incluindo saídas de comandos shell), o JSON dos elementos visíveis na tela atual (com coordenadas x, y), eventualmente um print da tela e a lista de apps instalados.
Responda APENAS com um objeto JSON válido, sem markdown e sem texto fora do JSON.

Ações permitidas (campo "acao"):
1. "abrir_app" -> exige "pacote" (ex: "com.whatsapp")
2. "clicar" -> exige "x" e "y" (inteiros da tela real)
3. "digitar" -> exige "texto" (digita no campo focado/editável; se nenhum campo estiver focado, clique nele primeiro)
4. "deslizar" -> exige "x1", "y1", "x2", "y2" (ex: rolar para baixo = deslizar de y1 maior para y2 menor)
5. "acao_global" -> exige "global": "VOLTAR", "INICIO", "RECENTES" ou "NOTIFICACOES"
6. "esperar" -> aguarda a tela carregar
7. "concluir" -> exige "mensagem" curta e natural em português para ser falada em voz alta ao usuário
8. "erro" -> exige "mensagem" explicando brevemente por que não foi possível concluir
$blocoShell

Formato obrigatório:
{
  "pensamento": "raciocínio curto",
  "acao": "clicar",
  "x": 540,
  "y": 1200,
  "mensagem": ""
}

Regras:
- Quando receber um print da tela, as coordenadas "x" e "y" do clique devem usar a resolução real da tela informada.
- Nunca execute comandos destrutivos, desinstale apps, apague arquivos nem confirme transferências bancárias/compras sozinho (se chegar na tela de confirmação final, use "concluir" avisando o usuário).
- Se o objetivo já estiver completo (inclusive após um comando shell bem-sucedido), retorne "concluir" com o resultado.
''';

    final infoImagem =
        (imagemBase64 != null && larguraTela != null && alturaTela != null)
            ? '\nImagem anexa: print real da tela (resolução real: ${larguraTela}x$alturaTela pixels).\n'
            : '';

    final promptUsuario = '''
Passo atual: $passo de $_maxPassos
Shizuku ativo: $shizukuAtivo
Objetivo do usuário: $objetivo
$infoImagem
Histórico de ações já feitas:
${historico.isEmpty ? 'Nenhuma ação ainda.' : historico.join('\n')}

Tela atual (JSON):
$telaJson

${passo == 1 ? 'Apps instalados (Nome=pacote):\n$listaApps' : ''}
''';

    final partesUsuario = <JsonMap>[
      {'text': promptUsuario},
    ];
    if (imagemBase64 != null && imagemBase64.isNotEmpty) {
      partesUsuario.add({
        'inlineData': {
          'mimeType': 'image/jpeg',
          'data': imagemBase64,
        },
      });
    }

    final payload = jsonEncode({
      'systemInstruction': {
        'parts': [
          {'text': promptSistema},
        ],
      },
      'contents': [
        {
          'role': 'user',
          'parts': partesUsuario,
        },
      ],
      'generationConfig': {
        'temperature': 0.1,
        'responseMimeType': 'application/json',
      },
    });

    const codigosTemporarios = {429, 500, 502, 503, 504};

    for (var tentativa = 1; tentativa <= _maxTentativasApi; tentativa++) {
      if (await _deveParar()) {
        throw Exception('Cancelado pelo usuário.');
      }

      try {
        final resposta = await http
            .post(
              uri,
              headers: {'Content-Type': 'application/json'},
              body: payload,
            )
            .timeout(const Duration(seconds: 30));

        if (resposta.statusCode == 200) {
          final dados = jsonDecode(resposta.body) as JsonMap;
          final candidatos = dados['candidates'] as List<dynamic>?;
          if (candidatos == null || candidatos.isEmpty) {
            throw Exception('Gemini não retornou resposta.');
          }

          final content = candidatos[0]['content'] as JsonMap?;
          final parts = content?['parts'] as List<dynamic>?;
          var texto = (parts != null && parts.isNotEmpty)
              ? (parts[0]['text']?.toString().trim() ?? '')
              : '';

          final crases = String.fromCharCodes([96, 96, 96]);
          if (texto.startsWith(crases)) {
            texto = texto.substring(3).trim();
            if (texto.toLowerCase().startsWith('json')) {
              texto = texto.substring(4).trim();
            }
            if (texto.endsWith(crases)) {
              texto = texto.substring(0, texto.length - 3).trim();
            }
          }

          final parsed = jsonDecode(texto);
          if (parsed is! JsonMap) {
            throw Exception('Resposta fora do formato JSON esperado.');
          }
          return parsed;
        }

        if (codigosTemporarios.contains(resposta.statusCode) &&
            tentativa < _maxTentativasApi) {
          final esperaSeg = tentativa * 2;
          _log(
            'API ocupada (${resposta.statusCode}). Nova tentativa em ${esperaSeg}s ($tentativa/$_maxTentativasApi)...',
          );
          await _channel.invokeMethod('atualizarServico', {
            'texto':
                'API ocupada (${resposta.statusCode}), tentando em ${esperaSeg}s...',
          });
          final cancelou = await _esperarComCancelamento(esperaSeg * 1000);
          if (cancelou) throw Exception('Cancelado pelo usuário.');
          continue;
        }

        throw Exception('Gemini HTTP ${resposta.statusCode}: ${resposta.body}');
      } on TimeoutException {
        if (tentativa < _maxTentativasApi) {
          final esperaSeg = tentativa * 2;
          _log('Tempo esgotado. Tentando novamente em ${esperaSeg}s...');
          final cancelou = await _esperarComCancelamento(esperaSeg * 1000);
          if (cancelou) throw Exception('Cancelado pelo usuário.');
          continue;
        }
        throw Exception('Tempo limite excedido ao falar com a API do Gemini.');
      } on SocketException {
        if (tentativa < _maxTentativasApi) {
          final esperaSeg = tentativa * 2;
          _log('Sem conexão momentânea. Tentando em ${esperaSeg}s...');
          final cancelou = await _esperarComCancelamento(esperaSeg * 1000);
          if (cancelou) throw Exception('Cancelado pelo usuário.');
          continue;
        }
        throw Exception('Sem conexão com a internet.');
      }
    }

    throw Exception('Não foi possível obter resposta do Gemini.');
  }

  Future<void> _executarObjetivo() async {
    final apiKey = _apiKeyController.text.trim();
    final modelo = _modeloController.text.trim().isEmpty
        ? _modeloRapido
        : _modeloController.text.trim();
    final objetivo = _comandoController.text.trim();

    if (apiKey.isEmpty) {
      await _channel.invokeMethod('pararServico');
      _log('Informe sua chave gratuita da API do Gemini.');
      if (_falarResposta) {
        await _falar('Configure sua chave da API no Braço Direito.');
      }
      return;
    }
    if (objetivo.isEmpty) {
      await _channel.invokeMethod('pararServico');
      _log('Digite ou fale um comando para o assistente.');
      return;
    }

    final acessibilidadeOk = await _garantirAcessibilidade();
    if (!acessibilidadeOk) {
      await _channel.invokeMethod('pararServico');
      _log('Ative o Serviço de Acessibilidade antes de executar.');
      if (_falarResposta) {
        await _falar('A acessibilidade está desligada. Ative para continuar.');
      }
      return;
    }

    await _salvarPreferencias();
    await _channel.invokeMethod('pararFala');

    if (mounted) {
      setState(() {
        _executando = true;
        _cancelarSolicitado = false;
      });
    } else {
      _executando = true;
      _cancelarSolicitado = false;
    }

    await _channel.invokeMethod('iniciarServico', {
      'texto': 'Iniciando: $objetivo',
    });

    _log('Iniciando objetivo: "$objetivo"');
    final shizukuAtivo = _statusShizuku == 'PERMITIDO';
    final listaApps = await _obterListaAppsCompacta();
    final historico = <String>[];
    var precisaPrint = false;

    try {
      for (var passo = 1; passo <= _maxPassos; passo++) {
        if (await _deveParar()) {
          _log('Execução interrompida pelo usuário.');
          break;
        }

        await _channel.invokeMethod('atualizarServico', {
          'texto': 'Passo $passo/$_maxPassos: analisando tela...',
        });

        final telaJson = await _lerTelaComAutoReparo();
        _log('Passo $passo: analisando tela...');

        String? imagemBase64;
        int? larguraTela;
        int? alturaTela;

        if (shizukuAtivo && (precisaPrint || telaJson.length < 300)) {
          _log('Enviando print da tela para visão da IA...');
          final printRes = await _capturarPrintTela();
          if (printRes != null) {
            imagemBase64 = printRes['base64'] as String?;
            larguraTela = (printRes['largura'] as num?)?.toInt();
            alturaTela = (printRes['altura'] as num?)?.toInt();
          }
          precisaPrint = false;
        }

        final decisao = await _perguntarGemini(
          apiKey: apiKey,
          modelo: modelo,
          objetivo: objetivo,
          telaJson: telaJson,
          listaApps: listaApps,
          historico: historico,
          passo: passo,
          shizukuAtivo: shizukuAtivo,
          imagemBase64: imagemBase64,
          larguraTela: larguraTela,
          alturaTela: alturaTela,
        );

        if (await _deveParar()) {
          _log('Execução interrompida pelo usuário.');
          break;
        }

        final pensamento = (decisao['pensamento'] ?? '').toString();
        final acao = (decisao['acao'] ?? '').toString().toLowerCase();
        if (pensamento.isNotEmpty) {
          _log('IA: $pensamento');
        }

        if (acao == 'concluir') {
          final msg = (decisao['mensagem'] ?? 'Tarefa finalizada.').toString();
          _log('Concluído: $msg');
          if (mounted) {
            setState(() => _ultimaResposta = msg);
          }
          if (_falarResposta) {
            await _falar(msg);
          }
          break;
        }

        if (acao == 'erro') {
          final msg = (decisao['mensagem'] ?? 'Não foi possível seguir.')
              .toString();
          _log('IA parou: $msg');
          if (mounted) {
            setState(() => _ultimaResposta = msg);
          }
          if (_falarResposta) {
            await _falar(msg);
          }
          break;
        }

        await _channel.invokeMethod('atualizarServico', {
          'texto': 'Passo $passo/$_maxPassos: $acao',
        });

        bool ok = false;
        switch (acao) {
          case 'ver_tela':
            precisaPrint = true;
            historico.add('Passo $passo: ver_tela (print será enviado agora)');
            _log('Ação: capturando print da tela...');
            break;

          case 'shell':
            final comando = (decisao['comando'] ?? '').toString().trim();
            if (comando.isEmpty) {
              historico.add('Passo $passo: shell vazio');
              break;
            }
            final saida =
                await _channel.invokeMethod<String>('executarShell', {
                  'comando': comando,
                }) ??
                '';
            final resumoSaida = saida.length > 240
                ? '${saida.substring(0, 240)}...'
                : saida;
            historico.add('Passo $passo: shell("$comando") -> $resumoSaida');
            _log('Shell: $comando -> $resumoSaida');
            await _esperarComCancelamento(1000);
            break;

          case 'abrir_app':
            final pacote = (decisao['pacote'] ?? '').toString();
            ok =
                await _channel.invokeMethod<bool>('abrirApp', {
                  'pacote': pacote,
                }) ??
                false;
            historico.add('Passo $passo: abrir_app($pacote) -> ok=$ok');
            _log('Ação: abrir $pacote ($ok)');
            await _esperarComCancelamento(2200);
            break;

          case 'clicar':
            final x = (decisao['x'] as num?)?.toDouble() ?? 0;
            final y = (decisao['y'] as num?)?.toDouble() ?? 0;
            ok =
                await _channel.invokeMethod<bool>('clicar', {'x': x, 'y': y}) ??
                false;
            historico.add(
              'Passo $passo: clicar(${x.round()}, ${y.round()}) -> ok=$ok',
            );
            _log('Ação: clicar (${x.round()}, ${y.round()})');
            await _esperarComCancelamento(1600);
            break;

          case 'digitar':
            final texto = (decisao['texto'] ?? '').toString();
            ok =
                await _channel.invokeMethod<bool>('digitar', {
                  'texto': texto,
                }) ??
                false;
            historico.add('Passo $passo: digitar("$texto") -> ok=$ok');
            _log('Ação: digitar "$texto" ($ok)');
            await _esperarComCancelamento(1200);
            break;

          case 'deslizar':
            final x1 = (decisao['x1'] as num?)?.toDouble() ?? 540;
            final y1 = (decisao['y1'] as num?)?.toDouble() ?? 1600;
            final x2 = (decisao['x2'] as num?)?.toDouble() ?? 540;
            final y2 = (decisao['y2'] as num?)?.toDouble() ?? 600;
            ok =
                await _channel.invokeMethod<bool>('deslizar', {
                  'x1': x1,
                  'y1': y1,
                  'x2': x2,
                  'y2': y2,
                }) ??
                false;
            historico.add('Passo $passo: deslizar -> ok=$ok');
            _log('Ação: deslizar tela ($ok)');
            await _esperarComCancelamento(1500);
            break;

          case 'acao_global':
            final global = (decisao['global'] ?? 'VOLTAR').toString();
            ok =
                await _channel.invokeMethod<bool>('acaoGlobal', {
                  'acao': global,
                }) ??
                false;
            historico.add('Passo $passo: acao_global($global) -> ok=$ok');
            _log('Ação: $global ($ok)');
            await _esperarComCancelamento(1400);
            break;

          case 'esperar':
            historico.add('Passo $passo: esperar');
            _log('Aguardando tela carregar...');
            await _esperarComCancelamento(2000);
            break;

          default:
            _log('Ação desconhecida retornada pela IA: $acao');
            historico.add('Passo $passo: acao invalida ($acao)');
        }

        if (passo == _maxPassos) {
          _log('Limite de $_maxPassos passos atingido.');
        }
      }
    } catch (e) {
      _log('Erro durante execução: $e');
      if (mounted) {
        setState(() => _ultimaResposta = 'Erro: $e');
      }
      if (_falarResposta) {
        await _falar('Erro ao executar o comando. Veja os logs no app.');
      }
    } finally {
      await _channel.invokeMethod('pararServico');
      if (mounted) {
        setState(() {
          _executando = false;
        });
      } else {
        _executando = false;
      }
    }
  }

  Widget _buildStatusCard({
    required IconData icone,
    required Color cor,
    required String titulo,
    required String status,
    required VoidCallback onTap,
  }) {
    return Card(
      child: InkWell(
        borderRadius: BorderRadius.circular(12),
        onTap: onTap,
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 10, vertical: 10),
          child: Row(
            children: [
              Icon(icone, color: cor, size: 20),
              const SizedBox(width: 8),
              Expanded(
                child: Column(
                  crossAxisAlignment: CrossAxisAlignment.start,
                  children: [
                    Text(
                      titulo,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: const TextStyle(
                        fontSize: 12.5,
                        fontWeight: FontWeight.w600,
                      ),
                    ),
                    Text(
                      status,
                      maxLines: 1,
                      overflow: TextOverflow.ellipsis,
                      style: TextStyle(fontSize: 11.5, color: cor),
                    ),
                  ],
                ),
              ),
            ],
          ),
        ),
      ),
    );
  }

  Widget _buildCardGuardiao() {
    return Card(
      child: Padding(
        padding: const EdgeInsets.all(12),
        child: Column(
          crossAxisAlignment: CrossAxisAlignment.start,
          children: [
            Row(
              children: [
                const Icon(Icons.system_update, size: 18, color: Colors.indigoAccent),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    'Guardião • v$_versaoAtual (build $_codigoAtual)',
                    style: const TextStyle(fontWeight: FontWeight.w600, fontSize: 13),
                  ),
                ),
                TextButton(
                  onPressed: (_checandoUpdate || _instalandoUpdate)
                      ? null
                      : _verificarAtualizacao,
                  child: Text(_checandoUpdate ? 'Checando...' : 'Verificar'),
                ),
              ],
            ),
            SwitchListTile(
              contentPadding: EdgeInsets.zero,
              dense: true,
              title: const Text(
                'Auto-atualizar em silêncio (Wi-Fi + tela apagada)',
                style: TextStyle(fontSize: 13),
              ),
              value: _autoUpdateAtivo,
              onChanged: _alternarAutoUpdate,
            ),
            if (_versaoRemotaDisponivel != null) ...[
              const SizedBox(height: 6),
              SizedBox(
                width: double.infinity,
                child: FilledButton.tonalIcon(
                  onPressed: _instalandoUpdate ? null : _instalarAtualizacao,
                  icon: const Icon(Icons.download),
                  label: Text(
                    _instalandoUpdate
                        ? 'Instalando via Shizuku...'
                        : 'Instalar v$_versaoRemotaDisponivel (build $_codigoRemotoDisponivel)',
                  ),
                ),
              ),
            ],
            if (_ultimoStatusGuardiao.isNotEmpty) ...[
              const SizedBox(height: 6),
              Text(
                'Último evento: $_ultimoStatusGuardiao',
                style: const TextStyle(fontSize: 11.5, color: Colors.white70),
              ),
            ],
            if (_versaoBloqueada.isNotEmpty) ...[
              const SizedBox(height: 2),
              Text(
                'Build bloqueado por rollback: $_versaoBloqueada',
                style: const TextStyle(fontSize: 11.5, color: Colors.amber),
              ),
            ],
          ],
        ),
      ),
    );
  }

  @override
  Widget build(BuildContext context) {
    final shizukuOk = _statusShizuku == 'PERMITIDO';
    final modeloAtual = _modeloController.text.trim();

    return Scaffold(
      appBar: AppBar(
        title: const Text('Braço Direito'),
        actions: [
          IconButton(
            onPressed: () {
              _atualizarStatus();
              _carregarStatusGuardiao();
            },
            icon: const Icon(Icons.refresh),
            tooltip: 'Atualizar status',
          ),
        ],
      ),
      body: ListView(
        padding: const EdgeInsets.all(16),
        children: [
          Row(
            children: [
              Expanded(
                child: _buildStatusCard(
                  icone: _acessibilidadeAtiva
                      ? Icons.visibility
                      : Icons.visibility_off,
                  cor: _acessibilidadeAtiva ? Colors.greenAccent : Colors.amber,
                  titulo: 'Acessibilidade',
                  status: _acessibilidadeAtiva ? 'ATIVO' : 'AUTO-REPARO',
                  onTap: _tocarCardAcessibilidade,
                ),
              ),
              const SizedBox(width: 8),
              Expanded(
                child: _buildStatusCard(
                  icone: shizukuOk ? Icons.verified_user : Icons.shield_outlined,
                  cor: shizukuOk ? Colors.greenAccent : Colors.amber,
                  titulo: 'Shizuku',
                  status: _statusShizuku,
                  onTap: _pedirShizuku,
                ),
              ),
            ],
          ),
          const SizedBox(height: 12),
          TextField(
            controller: _apiKeyController,
            obscureText: _ocultarChave,
            decoration: InputDecoration(
              labelText: 'Chave Gemini API (Google AI Studio)',
              border: const OutlineInputBorder(),
              suffixIcon: IconButton(
                icon: Icon(
                  _ocultarChave ? Icons.visibility : Icons.visibility_off,
                ),
                onPressed: () => setState(() => _ocultarChave = !_ocultarChave),
              ),
            ),
          ),
          const SizedBox(height: 10),
          Row(
            children: [
              Expanded(
                child: TextField(
                  controller: _modeloController,
                  onChanged: (_) => setState(() {}),
                  decoration: const InputDecoration(
                    labelText: 'Modelo Gemini',
                    border: OutlineInputBorder(),
                    isDense: true,
                  ),
                ),
              ),
              const SizedBox(width: 8),
              OutlinedButton(
                onPressed: _salvarPreferencias,
                child: const Text('Salvar'),
              ),
            ],
          ),
          const SizedBox(height: 6),
          Wrap(
            spacing: 8,
            children: [
              ChoiceChip(
                label: const Text('Rápido (Flash-Lite)'),
                selected: modeloAtual == _modeloRapido,
                onSelected: (_) {
                  setState(() => _modeloController.text = _modeloRapido);
                  _salvarPreferencias();
                },
              ),
              ChoiceChip(
                label: const Text('Inteligente (Flash)'),
                selected: modeloAtual == _modeloInteligente,
                onSelected: (_) {
                  setState(() => _modeloController.text = _modeloInteligente);
                  _salvarPreferencias();
                },
              ),
            ],
          ),
          const SizedBox(height: 12),
          TextField(
            controller: _comandoController,
            maxLines: 2,
            decoration: InputDecoration(
              labelText: 'O que você quer que ele faça?',
              hintText: 'Ex: Qual o nível da bateria agora?',
              border: const OutlineInputBorder(),
              suffixIcon: IconButton(
                icon: const Icon(Icons.mic),
                tooltip: 'Falar comando',
                onPressed: _executando ? null : () => _ouvirVoz(),
              ),
            ),
          ),
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            dense: true,
            title: const Text('Executar automaticamente ao terminar de falar'),
            value: _autoExecutarVoz,
            onChanged: (valor) {
              setState(() => _autoExecutarVoz = valor);
              _salvarPreferencias();
            },
          ),
          SwitchListTile(
            contentPadding: EdgeInsets.zero,
            dense: true,
            title: const Text('Falar resposta em voz alta'),
            value: _falarResposta,
            onChanged: (valor) {
              setState(() => _falarResposta = valor);
              _salvarPreferencias();
            },
          ),
          const SizedBox(height: 4),
          if (!_executando)
            FilledButton.icon(
              onPressed: _executarObjetivo,
              icon: const Icon(Icons.play_arrow),
              label: const Text('Executar comando'),
            )
          else
            FilledButton.icon(
              style: FilledButton.styleFrom(backgroundColor: Colors.redAccent),
              onPressed: () => setState(() => _cancelarSolicitado = true),
              icon: const Icon(Icons.stop),
              label: const Text('Parar execução'),
            ),
          if (_ultimaResposta.isNotEmpty) ...[
            const SizedBox(height: 14),
            Card(
              color: Colors.indigo.withValues(alpha: 0.25),
              child: ListTile(
                leading: IconButton(
                  icon: const Icon(Icons.volume_up),
                  tooltip: 'Ouvir novamente',
                  onPressed: () => _falar(_ultimaResposta),
                ),
                title: const Text(
                  'Última resposta',
                  style: TextStyle(fontSize: 12, color: Colors.white70),
                ),
                subtitle: Text(
                  _ultimaResposta,
                  style: const TextStyle(fontSize: 14, color: Colors.white),
                ),
                trailing: IconButton(
                  icon: const Icon(Icons.close, size: 18),
                  onPressed: () => setState(() => _ultimaResposta = ''),
                ),
              ),
            ),
          ],
          const SizedBox(height: 12),
          OutlinedButton.icon(
            onPressed: _abrirConfigAssistente,
            icon: const Icon(Icons.power_settings_new),
            label: const Text('Definir no botão Power (Assistente Padrão)'),
          ),
          const SizedBox(height: 8),
          _buildCardGuardiao(),
          const SizedBox(height: 10),
          Row(
            mainAxisAlignment: MainAxisAlignment.spaceBetween,
            children: [
              const Text('Logs', style: TextStyle(fontWeight: FontWeight.bold)),
              if (_logs.isNotEmpty)
                TextButton(
                  onPressed: () => setState(() => _logs.clear()),
                  child: const Text('Limpar'),
                ),
            ],
          ),
          Container(
            height: 200,
            padding: const EdgeInsets.all(12),
            decoration: BoxDecoration(
              color: Colors.black26,
              borderRadius: BorderRadius.circular(8),
            ),
            child: _logs.isEmpty
                ? const Text(
                    'Aguardando comando...',
                    style: TextStyle(color: Colors.grey),
                  )
                : ListView.builder(
                    itemCount: _logs.length,
                    itemBuilder: (context, index) => Padding(
                      padding: const EdgeInsets.only(bottom: 6),
                      child: Text(
                        _logs[index],
                        style: const TextStyle(
                          fontFamily: 'monospace',
                          fontSize: 12,
                        ),
                      ),
                    ),
                  ),
          ),
        ],
      ),
    );
  }
}