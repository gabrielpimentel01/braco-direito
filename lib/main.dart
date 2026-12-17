import 'package:flutter/material.dart';
import 'package:flutter/services.dart';
import 'package:shared_preferences/shared_preferences.dart';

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

  final _apiKeyController = TextEditingController();
  final _modeloController = TextEditingController(text: _modeloRapido);
  final _comandoController = TextEditingController();

  bool _acessibilidadeAtiva = false;
  String _statusShizuku = 'DESCONHECIDO';
  bool _executando = false;
  bool _ouvindoVoz = false;
  bool _reparandoAcessibilidade = false;
  bool _ocultarChave = true;
  bool _autoExecutarVoz = true;
  bool _falarResposta = true;
  String _ultimaResposta = '';
  List<String> _logs = [];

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
    await _sincronizarEstadoAgente();

    final modoSaude =
        await _channel.invokeMethod<bool>('ehChecagemSaude') ?? false;
    await _channel.invokeMethod<bool>('confirmarSaudeVersao');

    await _atualizarStatus();
    await _carregarStatusGuardiao();
    if (_autoUpdateAtivo) {
      try {
        await _channel.invokeMethod('configurarAutoUpdate', {'ativo': true});
      } catch (_) {}
    }

    if (!_acessibilidadeAtiva && _statusShizuku == 'PERMITIDO') {
      await _garantirAcessibilidade();
    }

    if (modoSaude) return;

    await _channel.invokeMethod('pedirNotificacao');
    await Future.delayed(const Duration(milliseconds: 350));
    final gatilho =
        await _channel.invokeMethod<bool>('consumirGatilhoVoz') ?? false;
    if (gatilho && mounted) {
      await _ouvirVoz(forcarExecucao: true);
    }
  }

  Future<dynamic> _tratarChamadaNativa(MethodCall call) async {
    if (call.method == 'dispararVoz') {
      await Future.delayed(const Duration(milliseconds: 250));
      if (mounted) {
        await _ouvirVoz(forcarExecucao: true);
      }
    } else if (call.method == 'estadoAgenteAtualizado') {
      final dados = call.arguments;
      if (dados is Map && mounted) {
        _aplicarEstadoAgente(dados);
      }
    }
  }

  void _aplicarEstadoAgente(Map dados) {
    final logsBrutos = dados['logs'];
    final listaLogs = logsBrutos is List
        ? logsBrutos.map((e) => e.toString()).toList()
        : <String>[];
    setState(() {
      _executando = dados['executando'] == true;
      _ultimaResposta = (dados['ultimaResposta'] ?? '').toString();
      _logs = listaLogs;
    });
  }

  Future<void> _sincronizarEstadoAgente() async {
    try {
      final res = await _channel.invokeMapMethod<String, dynamic>(
        'obterEstadoAgente',
      );
      if (res != null && mounted) {
        _aplicarEstadoAgente(res);
      }
    } catch (_) {}
  }

  Future<void> _abrirConfigAssistente() async {
    try {
      final ok =
          await _channel.invokeMethod<bool>('abrirConfigAssistente') ?? false;
      if (!ok) {
        await _log(
          'Abra Configurações > Apps > Apps padrão > Assistente digital e escolha Braço Direito.',
        );
      }
    } catch (e) {
      await _log('Erro ao abrir ajustes de assistente: $e');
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
      _sincronizarEstadoAgente();
    }
  }

  Future<void> _log(String texto) async {
    try {
      await _channel.invokeMethod('adicionarLogAgente', {'texto': texto});
    } catch (_) {}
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
      await _log(
        ativo
            ? 'Guardião agendado (Wi-Fi + tela apagada a cada 6h).'
            : 'Atualização automática em segundo plano desativada.',
      );
    } catch (e) {
      await _log('Erro ao configurar Guardião: $e');
    }
  }

  Future<void> _verificarAtualizacao() async {
    if (_checandoUpdate || _instalandoUpdate) return;
    setState(() => _checandoUpdate = true);
    await _log('Guardião: consultando GitHub Releases...');
    try {
      final res = await _channel.invokeMapMethod<String, dynamic>(
        'verificarAtualizacao',
      );
      if (!mounted || res == null) return;

      if (res['ok'] != true) {
        await _log('Guardião: ${res['erro'] ?? 'falha ao consultar'}');
        return;
      }

      if (res['bloqueada'] == true) {
        await _log(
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
        await _log('Nova versão disponível: v$vRemota (build $cRemoto).');
      } else {
        setState(() {
          _versaoRemotaDisponivel = null;
          _codigoRemotoDisponivel = null;
        });
        await _log(
          'App atualizado: v${res['versaoAtual']} (build ${res['codigoAtual']}).',
        );
      }
    } catch (e) {
      await _log('Erro ao verificar atualização: $e');
    } finally {
      if (mounted) {
        setState(() => _checandoUpdate = false);
      }
    }
  }

  Future<void> _instalarAtualizacao() async {
    if (_instalandoUpdate || _executando) return;
    if (_statusShizuku != 'PERMITIDO') {
      await _log('Guardião: autorize o Shizuku antes de instalar.');
      return;
    }

    setState(() => _instalandoUpdate = true);
    await _log(
      'Guardião: fazendo backup, baixando APK e iniciando instalação via Shizuku...',
    );
    try {
      final res = await _channel.invokeMapMethod<String, dynamic>(
        'aplicarAtualizacao',
      );
      if (!mounted || res == null) return;
      await _log('Guardião: ${res['mensagem'] ?? 'sem resposta'}');
      await _carregarStatusGuardiao();
    } catch (e) {
      await _log('Erro ao instalar atualização: $e');
    } finally {
      if (mounted) {
        setState(() => _instalandoUpdate = false);
      }
    }
  }

  Future<void> _sincronizarConfigNativa() async {
    try {
      await _channel.invokeMethod('salvarConfigNativa', {
        'apiKey': _apiKeyController.text.trim(),
        'modelo': _modeloController.text.trim().isEmpty
            ? _modeloRapido
            : _modeloController.text.trim(),
        'falarResposta': _falarResposta,
      });
    } catch (_) {}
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
    await _sincronizarConfigNativa();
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
    await _sincronizarConfigNativa();
    await _log('Configurações salvas.');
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
      await _log('Erro ao checar status: ${e.message}');
    }
  }

  Future<bool> _garantirAcessibilidade() async {
    await _atualizarStatus();
    if (_acessibilidadeAtiva) return true;
    if (_statusShizuku != 'PERMITIDO' || _reparandoAcessibilidade) {
      return false;
    }

    _reparandoAcessibilidade = true;
    await _log('Acessibilidade desligada. Religando via Shizuku...');
    try {
      final ok =
          await _channel.invokeMethod<bool>('religarAcessibilidade') ?? false;
      await _atualizarStatus();
      if (ok && _acessibilidadeAtiva) {
        await _log('Acessibilidade religada automaticamente.');
        return true;
      }
      await _log('Não foi possível religar via Shizuku.');
      return false;
    } catch (e) {
      await _log('Falha ao religar Acessibilidade: $e');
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
      await _log('Shizuku: ${res ?? 'SEM RESPOSTA'}');
      await Future.delayed(const Duration(milliseconds: 600));
      await _atualizarStatus();
    } on PlatformException catch (e) {
      await _log('Erro Shizuku: ${e.message}');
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
      await _log('Voz captada: "$texto"');
      if (forcarExecucao || _autoExecutarVoz) {
        await _executarObjetivo();
      }
    } on PlatformException catch (e) {
      await _log('Erro voz: ${e.message}');
    } finally {
      _ouvindoVoz = false;
    }
  }

  Future<void> _executarObjetivo() async {
    final apiKey = _apiKeyController.text.trim();
    final objetivo = _comandoController.text.trim();

    if (apiKey.isEmpty) {
      await _log('Informe sua chave gratuita da API do Gemini.');
      return;
    }
    if (objetivo.isEmpty) {
      await _log('Digite ou fale um comando para o assistente.');
      return;
    }

    await _salvarPreferencias();
    await _channel.invokeMethod('pararFala');
    final ok =
        await _channel.invokeMethod<bool>('executarObjetivoNativo', {
          'objetivo': objetivo,
        }) ??
        false;
    if (!ok) {
      await _log('Não foi possível iniciar o serviço do assistente.');
    }
  }

  Future<void> _pararExecucao() async {
    await _channel.invokeMethod('pararExecucaoNativa');
    await _channel.invokeMethod('pararFala');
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
                const Icon(
                  Icons.system_update,
                  size: 18,
                  color: Colors.indigoAccent,
                ),
                const SizedBox(width: 8),
                Expanded(
                  child: Text(
                    'Guardião • v$_versaoAtual (build $_codigoAtual)',
                    style: const TextStyle(
                      fontWeight: FontWeight.w600,
                      fontSize: 13,
                    ),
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
              _sincronizarEstadoAgente();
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
              onPressed: _pararExecucao,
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
                  onPressed: () => _channel.invokeMethod('limparUltimaResposta'),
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
                  onPressed: () => _channel.invokeMethod('limparLogsAgente'),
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