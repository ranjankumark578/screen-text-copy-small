import 'dart:async';
import 'dart:convert';
import 'dart:ffi' hide Size;
import 'dart:io';
import 'dart:math' as math;
import 'dart:typed_data';
import 'dart:ui' as ui;
import 'dart:ui';
import 'package:qr_flutter/qr_flutter.dart';
import 'package:ffi/ffi.dart';
import 'package:file_picker/file_picker.dart';
import 'package:flutter/foundation.dart' show compute;
import 'package:flutter/material.dart';
import 'package:flutter/rendering.dart';
import 'package:flutter/services.dart';
import 'package:hotkey_manager/hotkey_manager.dart';
import 'package:share_plus/share_plus.dart';
import 'package:window_manager/window_manager.dart';

// ===== main.dart =====
Future<void> main(List<String> args) async {
  WidgetsFlutterBinding.ensureInitialized();
  await Settings.load();
  await windowManager.ensureInitialized();
  const options = WindowOptions(size: Size(620, 720), center: true, title: 'Screen Text Copy');
  windowManager.waitUntilReadyToShow(options, () async {
    await windowManager.show();
    await windowManager.focus();
  });
  runApp(App(openPath: args.isNotEmpty ? args.first : null)); // "Open with" passes the image path
}

class App extends StatelessWidget {
  const App({super.key, this.openPath});
  final String? openPath;

  @override
  Widget build(BuildContext context) => MaterialApp(
        title: 'Screen Text Copy',
        debugShowCheckedModeBanner: false,
        theme: ThemeData(brightness: Brightness.dark, useMaterial3: true, colorSchemeSeed: const Color(0xFF3F8CFF)),
        home: Shell(openPath: openPath),
      );
}

/// Owns the current screenshot / opened image. null = home page.
class Shell extends StatefulWidget {
  const Shell({super.key, this.openPath});
  final String? openPath;

  @override
  State<Shell> createState() => _ShellState();
}

class _ShellState extends State<Shell> {
  ui.Image? _image;
  bool _fromCapture = false;
  bool _busy = false;
  bool _hotkeyOk = false;
  String? _error;

  @override
  void initState() {
    super.initState();
    _registerHotkey();
    final p = widget.openPath;
    if (p != null) WidgetsBinding.instance.addPostFrameCallback((_) => _openFile(p));
  }

  @override
  void dispose() {
    unawaited(hotKeyManager.unregisterAll());
    super.dispose();
  }

  Future<void> _registerHotkey() async {
    try {
      await hotKeyManager.unregisterAll();
      await hotKeyManager.register(
        HotKey(key: PhysicalKeyboardKey.keyT, modifiers: [HotKeyModifier.control, HotKeyModifier.alt], scope: HotKeyScope.system),
        keyDownHandler: (_) => _capture(),
      );
      if (mounted) setState(() => _hotkeyOk = true);
    } catch (_) {
      if (mounted) setState(() => _hotkeyOk = false);
    }
  }

  /// Hide this window, grab the screen, then show the frozen copy full screen.
  Future<void> _capture() async {
    if (_busy || _image != null) return;
    _busy = true;
    try {
      await windowManager.minimize();
      await Future<void>.delayed(const Duration(milliseconds: 450)); // let the minimize animation finish
      final img = await captureScreen();
      if (!mounted) return;
      setState(() {
        _image = img;
        _fromCapture = true;
        _error = null;
      });
      await windowManager.restore();
      await windowManager.setAlwaysOnTop(true);
      await windowManager.setFullScreen(true);
      await windowManager.focus();
    } catch (e) {
      if (mounted) setState(() => _error = 'Could not capture the screen.');
      await windowManager.restore();
    } finally {
      _busy = false;
    }
  }

  String? _path; // file behind an opened image

  Future<void> _openImage() async {
    final r = await FilePicker.platform.pickFiles(type: FileType.image);
    final path = r?.files.single.path;
    if (path != null) await _openFile(path);
  }

  Future<void> _openFile(String path) async {
    try {
      final codec = await ui.instantiateImageCodec(await File(path).readAsBytes());
      final frame = await codec.getNextFrame();
      if (!mounted) return;
      setState(() {
        _image = frame.image;
        _path = path;
        _fromCapture = false;
        _error = null;
      });
    } catch (_) {
      if (mounted) setState(() => _error = "Couldn't open this image.");
    }
  }

  /// Back to the home page, and drop everything from this use.
  Future<void> _close() async {
    final old = _image;
    final fromCapture = _fromCapture;
    if (old == null) return;
    setState(() => _image = null);
    WidgetsBinding.instance.addPostFrameCallback((_) => old.dispose());
    if (fromCapture) {
      await windowManager.setFullScreen(false);
      await windowManager.setAlwaysOnTop(false);
      await windowManager.minimize();
    }
  }

  @override
  Widget build(BuildContext context) {
    final img = _image;
    if (img != null) {
      return SelectionScreen(
        key: ValueKey(img), // a fresh screen (and sheet) for every image
        image: img,
        original: _fromCapture ? null : _path,
        psm: _fromCapture ? 11 : 3, // 11: sparse text (screens); 3: automatic (documents and photos)
        onClose: _close,
      );
    }
    return HomePage(onCapture: _capture, onOpenImage: _openImage, hotkeyOk: _hotkeyOk, error: _error);
  }
}

// ===== capture.dart =====
// Plain Win32 GDI calls through dart:ffi (no plugin). Handles are passed as IntPtr.
final DynamicLibrary _user32 = DynamicLibrary.open('user32.dll');
final DynamicLibrary _gdi32 = DynamicLibrary.open('gdi32.dll');

final int Function(int) _getDC = _user32.lookupFunction<IntPtr Function(IntPtr), int Function(int)>('GetDC');
final int Function(int, int) _releaseDC =
    _user32.lookupFunction<Int32 Function(IntPtr, IntPtr), int Function(int, int)>('ReleaseDC');
final int Function(int) _getSystemMetrics =
    _user32.lookupFunction<Int32 Function(Int32), int Function(int)>('GetSystemMetrics');
final int Function(int) _createCompatibleDC =
    _gdi32.lookupFunction<IntPtr Function(IntPtr), int Function(int)>('CreateCompatibleDC');
final int Function(int, int, int) _createCompatibleBitmap =
    _gdi32.lookupFunction<IntPtr Function(IntPtr, Int32, Int32), int Function(int, int, int)>('CreateCompatibleBitmap');
final int Function(int, int) _selectObject =
    _gdi32.lookupFunction<IntPtr Function(IntPtr, IntPtr), int Function(int, int)>('SelectObject');
final int Function(int, int, int, int, int, int, int, int, int) _bitBlt = _gdi32.lookupFunction<
    Int32 Function(IntPtr, Int32, Int32, Int32, Int32, IntPtr, Int32, Int32, Uint32),
    int Function(int, int, int, int, int, int, int, int, int)>('BitBlt');
final int Function(int, int, int, int, Pointer<Uint8>, Pointer<Uint8>, int) _getDIBits = _gdi32.lookupFunction<
    Int32 Function(IntPtr, IntPtr, Uint32, Uint32, Pointer<Uint8>, Pointer<Uint8>, Uint32),
    int Function(int, int, int, int, Pointer<Uint8>, Pointer<Uint8>, int)>('GetDIBits');
final int Function(int) _deleteObject = _gdi32.lookupFunction<Int32 Function(IntPtr), int Function(int)>('DeleteObject');
final int Function(int) _deleteDC = _gdi32.lookupFunction<Int32 Function(IntPtr), int Function(int)>('DeleteDC');

const int _smCxScreen = 0, _smCyScreen = 1;
const int _srcCopy = 0x00CC0020, _captureBlt = 0x40000000; // CAPTUREBLT includes layered windows
const int _dibRgbColors = 0;

/// Grabs the primary monitor at its real (physical) resolution. Nothing is written to disk.
Future<ui.Image> captureScreen() async {
  final w = _getSystemMetrics(_smCxScreen);
  final h = _getSystemMetrics(_smCyScreen);
  if (w <= 0 || h <= 0) throw StateError('No screen size');

  final screen = _getDC(0);
  final mem = _createCompatibleDC(screen);
  final bmp = _createCompatibleBitmap(screen, w, h);
  final old = _selectObject(mem, bmp);
  final bmi = calloc<Uint8>(40); // BITMAPINFOHEADER
  final bits = calloc<Uint8>(w * h * 4);
  try {
    _bitBlt(mem, 0, 0, w, h, screen, 0, 0, _srcCopy | _captureBlt);
    _selectObject(mem, old); // GetDIBits needs the bitmap to be out of the DC

    final hdr = bmi.asTypedList(40).buffer.asByteData();
    hdr.setUint32(0, 40, Endian.little); // biSize
    hdr.setInt32(4, w, Endian.little); // biWidth
    hdr.setInt32(8, -h, Endian.little); // biHeight: negative = top-down rows
    hdr.setUint16(12, 1, Endian.little); // biPlanes
    hdr.setUint16(14, 32, Endian.little); // biBitCount (BGRA); biCompression stays 0 = BI_RGB
    if (_getDIBits(screen, bmp, 0, h, bits, bmi, _dibRgbColors) == 0) throw StateError('Screen copy failed');

    final pixels = Uint8List.fromList(bits.asTypedList(w * h * 4)); // copy out of native memory
    for (var i = 3; i < pixels.length; i += 4) {
      pixels[i] = 255; // GDI leaves alpha at 0
    }
    final done = Completer<ui.Image>();
    ui.decodeImageFromPixels(pixels, w, h, ui.PixelFormat.bgra8888, done.complete);
    return done.future;
  } finally {
    calloc.free(bits);
    calloc.free(bmi);
    _deleteObject(bmp);
    _deleteDC(mem);
    _releaseDC(0, screen);
  }
}

// ===== home_page.dart =====
/// Host privacy.html (e.g. GitHub Pages) and put its real address here. The same URL goes in the
/// Microsoft Store listing (and the Play Console for the Android app).
const String kPrivacyUrl = 'https://YOUR-USERNAME.github.io/screen-text-copy/privacy.html';

/// One screen: explains the app and offers the ways to start (same text as the Android app, with the Windows ways to start).
class HomePage extends StatelessWidget {
  const HomePage({
    super.key,
    required this.onCapture,
    required this.onOpenImage,
    required this.hotkeyOk,
    this.error,
  });

  final VoidCallback onCapture;
  final VoidCallback onOpenImage;
  final bool hotkeyOk;
  final String? error;

  @override
  Widget build(BuildContext context) {
    return Scaffold(
      body: SafeArea(
        child: SingleChildScrollView(
          padding: const EdgeInsets.all(24),
          child: Center(
            child: ConstrainedBox(
              constraints: const BoxConstraints(maxWidth: 560),
              child: Column(
                crossAxisAlignment: CrossAxisAlignment.start,
                children: [
                  const Text('Screen Text Copy', style: TextStyle(fontSize: 28, fontWeight: FontWeight.w600)),
                  const SizedBox(height: 16),
                  const Text(
                    'Copy text from anything on your screen or from any image. Reading and copying work offline; '
                    'the screen and images never leave your PC. Translate sends only the selected text to the '
                    'MyMemory translation service. Search opens your browser with what you choose.',
                    style: TextStyle(fontSize: 16, height: 1.4),
                  ),
                  const SizedBox(height: 16),
                  Text(
                    hotkeyOk
                        ? 'EASIEST: press Ctrl+Alt+T anywhere (keep this window open or minimized). The screen freezes; '
                            'drag over the words you want, then choose Copy or Translate. Press Esc to close.'
                        : 'The Ctrl+Alt+T shortcut could not be registered (another app may be using it). '
                            'Use the button below instead.',
                    style: const TextStyle(fontSize: 16, height: 1.4),
                  ),
                  const SizedBox(height: 16),
                  FilledButton(onPressed: onCapture, child: const Text('Capture the screen now')),
                  const SizedBox(height: 8),
                  OutlinedButton(onPressed: onOpenImage, child: const Text('Open an image')),
                  if (error != null) ...[
                    const SizedBox(height: 12),
                    Text(error!, style: TextStyle(color: Theme.of(context).colorScheme.error)),
                  ],
                  const SizedBox(height: 16),
                  TextButton(
                    onPressed: () => Process.run('rundll32', ['url.dll,FileProtocolHandler', kPrivacyUrl]),
                    child: const Text('Privacy policy'),
                  ),
                ],
              ),
            ),
          ),
        ),
      ),
    );
  }
}

// ===== image_enhance.dart =====
int _c(int v) => v < 0 ? 0 : (v > 255 ? 255 : v);

/// Makes blurry text easier for OCR (same maths as the Android app's ImageEnhance.kt).
/// [px] is RGBA. Converts to grayscale, stretches contrast so the darkest/lightest 1% become
/// black/white (undoes the washed-out look of blur), then sharpens edges with a 3x3 kernel.
Uint8List enhanceRgba(Uint8List px, int w, int h) {
  final n = w * h;
  final gray = Uint8List(n);
  final hist = List<int>.filled(256, 0);
  for (var i = 0; i < n; i++) {
    final l = (px[4 * i] * 299 + px[4 * i + 1] * 587 + px[4 * i + 2] * 114) ~/ 1000;
    gray[i] = l;
    hist[l]++;
  }
  final cut = (n * 0.01).toInt();
  var lo = 0, acc = 0;
  while (lo < 255 && acc + hist[lo] <= cut) {
    acc += hist[lo];
    lo++;
  }
  var hi = 255;
  acc = 0;
  while (hi > 0 && acc + hist[hi] <= cut) {
    acc += hist[hi];
    hi--;
  }
  if (hi - lo < 16) {
    lo = 0; // nearly flat image: leave contrast alone
    hi = 255;
  }
  final k = 255.0 / (hi - lo);
  for (var i = 0; i < n; i++) {
    gray[i] = _c(((gray[i] - lo) * k).toInt());
  }

  final out = Uint8List(n * 4);
  for (var y = 0; y < h; y++) {
    for (var x = 0; x < w; x++) {
      final i = y * w + x;
      final v = (x == 0 || y == 0 || x == w - 1 || y == h - 1)
          ? gray[i]
          : _c(5 * gray[i] - gray[i - 1] - gray[i + 1] - gray[i - w] - gray[i + w]);
      out[4 * i] = v;
      out[4 * i + 1] = v;
      out[4 * i + 2] = v;
      out[4 * i + 3] = 255;
    }
  }
  return out;
}

// ===== languages.dart =====
/// Languages offered as translation targets (codes understood by MyMemory).
const Map<String, String> kLanguages = {
  'af': 'Afrikaans', 'sq': 'Albanian', 'am': 'Amharic', 'ar': 'Arabic', 'hy': 'Armenian', 'az': 'Azerbaijani',
  'eu': 'Basque', 'be': 'Belarusian', 'bn': 'Bengali', 'bs': 'Bosnian', 'bg': 'Bulgarian', 'ca': 'Catalan',
  'ceb': 'Cebuano', 'zh-CN': 'Chinese (Simplified)', 'zh-TW': 'Chinese (Traditional)', 'co': 'Corsican',
  'hr': 'Croatian', 'cs': 'Czech', 'da': 'Danish', 'nl': 'Dutch', 'en': 'English', 'eo': 'Esperanto',
  'et': 'Estonian', 'fi': 'Finnish', 'fr': 'French', 'fy': 'Frisian', 'gl': 'Galician', 'ka': 'Georgian',
  'de': 'German', 'el': 'Greek', 'gu': 'Gujarati', 'ht': 'Haitian Creole', 'ha': 'Hausa', 'haw': 'Hawaiian',
  'he': 'Hebrew', 'hi': 'Hindi', 'hmn': 'Hmong', 'hu': 'Hungarian', 'is': 'Icelandic', 'ig': 'Igbo',
  'id': 'Indonesian', 'ga': 'Irish', 'it': 'Italian', 'ja': 'Japanese', 'jv': 'Javanese', 'kn': 'Kannada',
  'kk': 'Kazakh', 'km': 'Khmer', 'rw': 'Kinyarwanda', 'ko': 'Korean', 'ku': 'Kurdish', 'ky': 'Kyrgyz',
  'lo': 'Lao', 'la': 'Latin', 'lv': 'Latvian', 'lt': 'Lithuanian', 'lb': 'Luxembourgish', 'mk': 'Macedonian',
  'mg': 'Malagasy', 'ms': 'Malay', 'ml': 'Malayalam', 'mt': 'Maltese', 'mi': 'Maori', 'mr': 'Marathi',
  'mn': 'Mongolian', 'my': 'Myanmar (Burmese)', 'ne': 'Nepali', 'no': 'Norwegian', 'ny': 'Nyanja', 'or': 'Odia',
  'ps': 'Pashto', 'fa': 'Persian', 'pl': 'Polish', 'pt': 'Portuguese', 'pa': 'Punjabi', 'ro': 'Romanian',
  'ru': 'Russian', 'sm': 'Samoan', 'gd': 'Scots Gaelic', 'sr': 'Serbian', 'st': 'Sesotho', 'sn': 'Shona',
  'sd': 'Sindhi', 'si': 'Sinhala', 'sk': 'Slovak', 'sl': 'Slovenian', 'so': 'Somali', 'es': 'Spanish',
  'su': 'Sundanese', 'sw': 'Swahili', 'sv': 'Swedish', 'tl': 'Filipino', 'tg': 'Tajik', 'ta': 'Tamil',
  'tt': 'Tatar', 'te': 'Telugu', 'th': 'Thai', 'tr': 'Turkish', 'tk': 'Turkmen', 'uk': 'Ukrainian',
  'ur': 'Urdu', 'ug': 'Uyghur', 'uz': 'Uzbek', 'vi': 'Vietnamese', 'cy': 'Welsh', 'xh': 'Xhosa',
  'yi': 'Yiddish', 'yo': 'Yoruba', 'zu': 'Zulu',
};

/// Display name for a code such as "hi", "hi-IN" or "zh-CN". Unknown codes are shown as they are.
String languageName(String code) => kLanguages[code] ?? kLanguages[code.split('-').first] ?? code;

/// All codes, sorted by display name (for the language picker).
final List<String> sortedLanguageCodes = kLanguages.keys.toList()
  ..sort((a, b) => languageName(a).compareTo(languageName(b)));

/// The Windows display language if offered, else English.
String defaultTarget([String? locale]) {
  final lang = (locale ?? Platform.localeName).split(RegExp('[_-]')).first.toLowerCase();
  if (lang == 'zh') return 'zh-CN';
  return kLanguages.containsKey(lang) ? lang : 'en';
}

// ===== mymemory.dart =====
/// Optional: your email, sent as MyMemory's "de" parameter to raise the free daily limit
/// (roughly 5,000 -> 50,000 characters a day; see mymemory.translated.net/doc).
const String kMyMemoryEmail = '';

class ParseError implements Exception {
  const ParseError(this.message);
  final String message;
  @override
  String toString() => 'ParseError: $message';
}

/// The server answered with an HTTP error code.
class HttpError implements Exception {
  const HttpError(this.code);
  final int code;
  @override
  String toString() => 'HTTP $code';
}

/// MyMemory answered but refused: [status] 429 means the daily free limit is used up.
class ServiceError implements Exception {
  const ServiceError(this.status);
  final int status;
  @override
  String toString() => 'MyMemory status $status';
}

class Parsed {
  const Parsed(this.text, this.source, this.status);
  final String text;
  final String source; // detected language, may be empty
  final int status;
}

/// Response shape: {"responseData":{"translatedText":"...","detectedLanguage":"hi-IN"},"responseStatus":200,...}.
/// HTTP is 200 even for errors, so the status in the body decides.
Parsed parseMyMemory(String body) {
  dynamic root;
  try {
    root = jsonDecode(body);
  } catch (_) {
    throw const ParseError('not JSON');
  }
  if (root is! Map) throw const ParseError('not an object');
  final data = root['responseData'];
  if (data is! Map) throw const ParseError('no responseData');
  final raw = data['translatedText'];
  if (raw is! String) throw const ParseError('no translatedText');
  var status = 0;
  final st = root['responseStatus'];
  if (st is num) {
    status = st.toInt();
  } else if (st is String) {
    status = int.tryParse(st) ?? 0;
  }
  if (raw.startsWith('MYMEMORY WARNING')) status = 429; // the quota message comes back as the "translation"
  final det = data['detectedLanguage'];
  return Parsed(_unescape(raw), det is String ? det : '', status);
}

/// MyMemory returns HTML entities inside the text.
String _unescape(String t) => t
    .replaceAll('&#39;', "'")
    .replaceAll('&quot;', '"')
    .replaceAll('&lt;', '<')
    .replaceAll('&gt;', '>')
    .replaceAll('&amp;', '&');

class TranslateResult {
  const TranslateResult(this.text, this.source, this.target);
  final String text;
  final String source; // detected language (may be empty)
  final String target;
}

/// Online translation through MyMemory: free, no API key, detects the source language.
/// The selected text IS sent to MyMemory.
Future<TranslateResult> translateText(String text, String target) async {
  var r = await _request(text, target);
  // Already in the target language: show English instead (unless English was the target).
  if (r.source.isNotEmpty && r.source.split('-').first == target.split('-').first && target != 'en') {
    r = await _request(text, 'en');
  }
  return r;
}

Future<TranslateResult> _request(String text, String target) async {
  var source = '';
  final out = StringBuffer();
  final parts = chunks(text);
  for (var i = 0; i < parts.length; i++) {
    final p = parseMyMemory(await _get(parts[i], target));
    if (p.status != 200) throw ServiceError(p.status);
    if (i == 0) {
      source = p.source;
    } else {
      out.write('\n');
    }
    out.write(p.text);
  }
  return TranslateResult(out.toString().trim(), source, target);
}

Future<String> _get(String q, String target) async {
  final client = HttpClient()..connectionTimeout = const Duration(seconds: 15);
  try {
    final uri = Uri.https('api.mymemory.translated.net', '/get', {
      'q': q,
      'langpair': 'Autodetect|$target',
      if (kMyMemoryEmail.isNotEmpty) 'de': kMyMemoryEmail,
    });
    final req = await client.getUrl(uri);
    final res = await req.close().timeout(const Duration(seconds: 30));
    if (res.statusCode != 200) {
      await res.drain<void>();
      throw HttpError(res.statusCode);
    }
    return await res.transform(utf8.decoder).join();
  } finally {
    client.close();
  }
}

/// Short, user-facing text for a failed translation.
String translateErrorMessage(Object e) {
  if (e is ServiceError && e.status == 429) return "Today's free translation limit is used up. Try again tomorrow.";
  if (e is ServiceError) return 'The translation service refused the request (${e.status}).';
  if (e is HttpError) return 'The translation service returned an error (${e.code}). Try again later.';
  if (e is ParseError) return 'The translation service sent an unexpected reply. Try again.';
  if (e is IOException || e is TimeoutException) return 'No internet connection. Translate needs to be online.';
  return "Couldn't translate this text.";
}

// ===== ocr.dart =====
/// The bundled Tesseract program could not be run.
class OcrUnavailable implements Exception {
  const OcrUnavailable();
  @override
  String toString() => 'OcrUnavailable';
}

class OcrResult {
  const OcrResult(this.words, this.score);
  final List<Word> words;
  final double score; // sum of (confidence x characters)
}

/// Parses Tesseract TSV output (`-c tessedit_create_tsv=1`). Columns:
/// level page block par line word left top width height conf text. Level 5 = a word.
/// Words below [minConf] (0-100) are dropped as noise.
OcrResult parseTsv(String tsv, {double minConf = 40}) {
  final words = <Word>[];
  final lineIds = <String, int>{};
  var score = 0.0;
  for (final raw in const LineSplitter().convert(tsv)) {
    final c = raw.split('\t');
    if (c.length < 12 || c[0] != '5') continue; // the header row starts with "level"
    final conf = double.tryParse(c[10]);
    if (conf == null || conf < minConf) continue;
    final text = c.sublist(11).join('\t').trim();
    if (text.isEmpty) continue;
    final left = double.tryParse(c[6]), top = double.tryParse(c[7]);
    final w = double.tryParse(c[8]), h = double.tryParse(c[9]);
    if (left == null || top == null || w == null || h == null) continue;
    final line = lineIds.putIfAbsent('${c[2]}_${c[3]}_${c[4]}', () => lineIds.length);
    words.add(Word(text, Rect.fromLTWH(left, top, w, h), line));
    score += conf / 100 * text.runes.length;
  }
  return OcrResult(words, score);
}

class _Pass {
  const _Pass(this.model, this.res);
  final int model;
  final OcrResult res;
}

class _Enhanced {
  const _Enhanced(this.png, this.scale);
  final Uint8List png;
  final double scale;
}

Uint8List _enhanceTask(List<Object> a) => enhanceRgba(a[0] as Uint8List, a[1] as int, a[2] as int);

/// Word-level OCR with the bundled Tesseract (offline).
/// Pass 1 runs every language group at once on the image as is and keeps the result Tesseract is
/// most confident about. Pass 2 re-reads an upscaled, contrast-stretched, sharpened copy with the
/// winning group, which recovers text that blur or low resolution hid; it wins only if it clearly
/// finds more. The same idea as the Android app.
class OcrEngine {
  /// One group per script, like the Android models: Latin, Devanagari (Hindi/Nepali), Chinese, Japanese, Korean.
  static const List<List<String>> groups = [
    ['eng'],
    ['hin', 'nep', 'eng'],
    ['chi_sim', 'eng'],
    ['jpn', 'eng'],
    ['kor', 'eng'],
  ];

  /// [psm]: Tesseract page segmentation mode. 11 (sparse text) suits screenshots, 3 (automatic) suits documents/photos.
  /// [onFirst] is called as soon as the fast first pass has words, so they can be shown at once.
  static Future<List<Word>> run(ui.Image image, {required int psm, void Function(List<Word>)? onFirst}) async {
    final dir = await Directory.systemTemp.createTemp('stc_');
    try {
      final a = File('${dir.path}\\a.png');
      await a.writeAsBytes(await _png(image));
      final all = List<int>.generate(groups.length, (i) => i);
      final first = await _best(a.path, all, psm);
      if (first.res.words.isNotEmpty) onFirst?.call(first.res.words);

      var chosen = first.res.words;
      try {
        final enh = await _enhanced(image);
        final b = File('${dir.path}\\b.png');
        await b.writeAsBytes(enh.png);
        final second = await _best(b.path, first.model >= 0 ? [first.model] : all, psm);
        if (second.res.words.isNotEmpty && (first.res.words.isEmpty || second.res.score > first.res.score * 1.05)) {
          chosen = [
            for (final w in second.res.words)
              Word(
                w.text,
                Rect.fromLTRB(w.rect.left / enh.scale, w.rect.top / enh.scale, w.rect.right / enh.scale, w.rect.bottom / enh.scale),
                w.line,
              ),
          ];
        }
      } catch (_) {
        // the enhanced pass is optional: keep the first result
      }
      return chosen;
    } finally {
      try {
        await dir.delete(recursive: true); // nothing is kept on disk
      } catch (_) {}
    }
  }

  static Future<_Pass> _best(String path, List<int> models, int psm) async {
    final passes = await Future.wait(models.map((m) async {
      try {
        return _Pass(m, await _tess(path, groups[m], psm));
      } catch (_) {
        return null; // one group failing must not hide the others
      }
    }));
    final ok = passes.whereType<_Pass>().toList();
    if (ok.isEmpty) throw const OcrUnavailable();
    ok.sort((x, y) => y.res.score.compareTo(x.res.score));
    final top = ok.first;
    return top.res.score <= 0 ? const _Pass(-1, OcrResult([], 0)) : top;
  }

  static String _home() => '${File(Platform.resolvedExecutable).parent.path}\\tesseract';

  static Future<OcrResult> _tess(String image, List<String> langs, int psm) async {
    final exeFile = File('${_home()}\\tesseract.exe');
    final tessdata = Directory('${_home()}\\tessdata');
    final proc = await Process.start(
      exeFile.existsSync() ? exeFile.path : 'tesseract', // falls back to a Tesseract on PATH when developing
      [
        image, 'stdout',
        '-l', langs.join('+'),
        if (tessdata.existsSync()) ...['--tessdata-dir', tessdata.path],
        '--psm', '$psm',
        '-c', 'tessedit_create_tsv=1',
      ],
      environment: {'OMP_THREAD_LIMIT': '1'}, // several groups run at once: one thread each
    );
    final out = utf8.decodeStream(proc.stdout);
    unawaited(proc.stderr.drain<void>());
    final code = await proc.exitCode.timeout(const Duration(seconds: 90), onTimeout: () {
      proc.kill();
      return -1;
    });
    final text = await out;
    if (code != 0) throw const OcrUnavailable();
    return parseTsv(text);
  }

  static Future<Uint8List> _png(ui.Image image) async {
    final bd = await image.toByteData(format: ui.ImageByteFormat.png);
    return bd!.buffer.asUint8List();
  }

  /// Upscale (up to 2x, capped at 3600 px on the long side), then contrast-stretch and sharpen.
  static Future<_Enhanced> _enhanced(ui.Image src) async {
    final big = math.max(src.width, src.height);
    final scale = math.max(1.0, math.min(2.0, 3600 / big));
    final w = (src.width * scale).round(), h = (src.height * scale).round();
    var scaled = src;
    if (scale != 1.0) {
      final rec = ui.PictureRecorder();
      ui.Canvas(rec).drawImageRect(
        src,
        ui.Rect.fromLTWH(0, 0, src.width.toDouble(), src.height.toDouble()),
        ui.Rect.fromLTWH(0, 0, w.toDouble(), h.toDouble()),
        ui.Paint()..filterQuality = ui.FilterQuality.high,
      );
      scaled = await rec.endRecording().toImage(w, h);
    }
    final bd = await scaled.toByteData(format: ui.ImageByteFormat.rawRgba);
    if (!identical(scaled, src)) scaled.dispose();
    final rgba = await compute(_enhanceTask, <Object>[bd!.buffer.asUint8List(), w, h]);
    final done = Completer<ui.Image>();
    ui.decodeImageFromPixels(rgba, w, h, ui.PixelFormat.rgba8888, done.complete);
    final img = await done.future;
    final png = await _png(img);
    img.dispose();
    return _Enhanced(png, scale);
  }
}

// ===== pill_toolbar.dart =====
/// Floating pill of text actions (Copy / Translate / ...) like the system selection toolbar.
class PillToolbar extends StatelessWidget {
  const PillToolbar({super.key, required this.actions});
  final List<(String, VoidCallback)> actions;

  @override
  Widget build(BuildContext context) => Material(
        color: const Color(0xFF2E2F33),
        elevation: 8,
        shape: const StadiumBorder(),
        clipBehavior: Clip.antiAlias,
        child: Row(
          mainAxisSize: MainAxisSize.min,
          children: [
            for (final (label, onTap) in actions)
              InkWell(
                onTap: onTap,
                child: Container(
                  height: 48,
                  constraints: const BoxConstraints(minWidth: 48),
                  padding: const EdgeInsets.symmetric(horizontal: 14),
                  alignment: Alignment.center,
                  child: Text(label, style: const TextStyle(fontSize: 14, color: kFg)),
                ),
              ),
          ],
        ),
      );
}

/// Puts the pill just above the selection ([anchor], in the parent's coordinates), or below it when
/// there is no room above, and keeps it inside the window. Same rules as the Android app.
class PillLayout extends SingleChildLayoutDelegate {
  const PillLayout(this.anchor);
  final Rect anchor;

  @override
  BoxConstraints getConstraintsForChild(BoxConstraints c) => BoxConstraints.loose(Size(math.max(0.0, c.maxWidth - 16), c.maxHeight));

  @override
  Offset getPositionForChild(Size size, Size child) {
    const side = 8.0, gap = 12.0;
    const top = side;
    final bottom = size.height - side;
    var y = anchor.top - child.height - gap; // preferred: above the selection
    if (y < top) {
      y = anchor.bottom + gap; // else below it
      if (y + child.height > bottom) y = anchor.top + gap; // else inside it (e.g. Select all)
    }
    y = y.clamp(top, math.max(top, bottom - child.height)).toDouble();
    final x = (anchor.center.dx - child.width / 2).clamp(side, math.max(side, size.width - child.width - side)).toDouble();
    return Offset(x, y);
  }

  @override
  bool shouldRelayout(PillLayout old) => old.anchor != anchor;
}

// ===== selection_model.dart =====
/// One recognized word. [rect] is in the source image's pixel space; [line] is its reading-order line index.
class Word {
  const Word(this.text, this.rect, this.line);
  final String text;
  final Rect rect;
  final int line;
}

/// How an image of [Size] is fitted (centered, aspect kept) inside a view.
class Fit {
  const Fit(this.scale, this.ox, this.oy);
  final double scale, ox, oy;

  factory Fit.of(Size image, Size view) {
    final s = math.min(view.width / image.width, view.height / image.height);
    return Fit(s, (view.width - image.width * s) / 2, (view.height - image.height * s) / 2);
  }

  Offset toImage(Offset v) => Offset((v.dx - ox) / scale, (v.dy - oy) / scale);
  Rect toView(Rect r) => Rect.fromLTRB(ox + r.left * scale, oy + r.top * scale, ox + r.right * scale, oy + r.bottom * scale);
}

/// Words plus a selected range [a]..[b] (in reading order), like normal text selection.
class SelectionModel {
  List<Word> words = const [];
  int a = -1, b = -1;

  /// Ignored (returns false) once the user has started selecting, so a late, better
  /// result never moves words under their pointer.
  bool setWords(List<Word> w) {
    if (a >= 0) return false;
    words = w;
    return true;
  }

  void selectAll() {
    if (words.isNotEmpty) {
      a = 0;
      b = words.length - 1;
    }
  }

  bool inSelection(int i) => a >= 0 && i >= math.min(a, b) && i <= math.max(a, b);

  String? selectedText() {
    if (a < 0 || b < 0 || words.isEmpty) return null;
    final lo = math.min(a, b), hi = math.min(math.max(a, b), words.length - 1);
    final sb = StringBuffer();
    for (var i = lo; i <= hi; i++) {
      if (i > lo) {
        final prev = words[i - 1].text, cur = words[i].text;
        if (words[i].line != words[i - 1].line) {
          sb.write('\n');
        } else if (!(isCjk(prev.substring(prev.length - 1)) && isCjk(cur.substring(0, 1)))) {
          sb.write(' ');
        }
      }
      sb.write(words[i].text);
    }
    return sb.toString();
  }

  /// Union of the selected words' boxes in view space, or null if nothing is selected.
  Rect? bounds(Fit fit) {
    if (a < 0 || b < 0 || words.isEmpty) return null;
    Rect? out;
    final lo = math.min(a, b), hi = math.min(math.max(a, b), words.length - 1);
    for (var i = lo; i <= hi; i++) {
      final r = fit.toView(words[i].rect);
      out = out == null ? r : out.expandToInclude(r);
    }
    return out;
  }

  /// Word under [p] (image space); nearest word within [slop], else -1.
  int hit(Offset p, double slop) {
    var best = -1;
    var bestD = double.infinity;
    for (var i = 0; i < words.length; i++) {
      final r = words[i].rect;
      final dx = math.max(math.max(r.left - p.dx, p.dx - r.right), 0.0);
      final dy = math.max(math.max(r.top - p.dy, p.dy - r.bottom), 0.0);
      final d = math.sqrt(dx * dx + dy * dy);
      if (d < bestD && d <= slop) {
        bestD = d;
        best = i;
      }
    }
    return best;
  }
}

// ===== selection_screen.dart =====
/// The frozen screen (or an opened image) with a transparent word layer on top.
/// Drag over words to select them; the toolbar floats next to the selection and the
/// bottom sheet shows the selected text live. A fresh instance is created for every use,
/// so nothing from the last one can show.
class SelectionScreen extends StatefulWidget {
  const SelectionScreen({super.key, required this.image, required this.psm, required this.onClose, this.original});
  final String? original;
  final ui.Image image;
  final int psm;
  final Future<void> Function() onClose;

  @override
  State<SelectionScreen> createState() => _SelectionScreenState();
}

class _SelectionScreenState extends State<SelectionScreen> {
  final model = SelectionModel();
  final sheet = SheetController();
  String? status = 'Reading text…';
  Rect? anchor;
  Fit? fit;
  Offset? _boxStart; // picture box being dragged, image pixels
  Rect? _box;
  String? _qr;
  String _qrNote = '';
  HttpServer? _server;
  VoidCallback? _online;
  bool _disposed = false;

  @override
  void initState() {
    super.initState();
    _ocr();
  }

  @override
  void dispose() {
    _disposed = true;
    _server?.close(force: true);
    sheet.dispose();
    super.dispose();
  }

  Future<void> _ocr() async {
    try {
      // Words appear as soon as the first (fast) pass has them; the enhanced pass may improve them later.
      final words = await OcrEngine.run(widget.image, psm: widget.psm, onFirst: _showWords);
      if (_disposed) return;
      if (words.isEmpty) {
        _fail('No text found');
        return;
      }
      _showWords(words);
    } catch (e) {
      if (!_disposed) _fail(e is OcrUnavailable ? 'The text reader is missing. Reinstall the app.' : 'Text reading failed');
    }
  }

  void _showWords(List<Word> w) {
    if (_disposed) return;
    setState(() {
      status = null;
      model.setWords(w);
    });
  }

  void _fail(String msg) {
    setState(() => status = msg);
    Future.delayed(const Duration(seconds: 3), () {
      if (!_disposed) widget.onClose();
    });
  }

  void _selectionChanged() => sheet.onSelectedText(model.selectedText());

  void _down(Offset p) {
    final f = fit;
    if (f == null) return;
    final q = f.toImage(p);
    // Starting away from text (or holding Shift) draws a picture box.
    final i = HardwareKeyboard.instance.isShiftPressed ? -1 : model.hit(q, 16 / f.scale);
    setState(() {
      _boxStart = i < 0 ? q : null;
      _box = null;
      model.a = i;
      model.b = i;
      anchor = null; // hide the toolbar while selecting
    });
    _selectionChanged();
  }

  void _move(Offset p) {
    final f = fit;
    if (f == null) return;
    if (_boxStart != null) {
      final full = Rect.fromLTWH(0, 0, widget.image.width.toDouble(), widget.image.height.toDouble());
      setState(() => _box = Rect.fromPoints(_boxStart!, f.toImage(p)).intersect(full));
      return;
    }
    if (model.a < 0) return;
    final i = model.hit(f.toImage(p), 48 / f.scale);
    if (i >= 0 && i != model.b) {
      setState(() => model.b = i);
      _selectionChanged();
    }
  }

  void _up() {
    final f = fit;
    final b = _box;
    setState(() {
      if (b != null && f != null && (b.width * f.scale < 24 || b.height * f.scale < 24)) _box = null;
      anchor = f == null ? null : (_box != null ? f.toView(_box!) : model.bounds(f));
    });
  }

  Future<void> _search() async {
    final t = model.selectedText();
    if (t == null) return;
    final url = Uri.https('www.google.com', '/search', {'q': t.length > 1500 ? t.substring(0, 1500) : t}).toString();
    await widget.onClose();
    await Process.run('rundll32', ['url.dll,FileProtocolHandler', url]);
  }

  Future<Uint8List> _boxPng() async {
    final r = _box!;
    final rec = ui.PictureRecorder();
    final out = Rect.fromLTWH(0, 0, r.width.roundToDouble(), r.height.roundToDouble());
    Canvas(rec).drawImageRect(widget.image, r, out, Paint());
    final img = await rec.endRecording().toImage(out.width.toInt(), out.height.toInt());
    final data = await img.toByteData(format: ui.ImageByteFormat.png);
    img.dispose();
    return data!.buffer.asUint8List();
  }

  /// Puts the boxed picture on the clipboard. The path goes in an environment variable, never in the script.
  Future<bool> _imageToClipboard() async {
    final dir = await Directory.systemTemp.createTemp('stc');
    try {
      final file = await File('${dir.path}\\box.png').writeAsBytes(await _boxPng());
      final res = await Process.run('powershell', [
        '-NoProfile',
        '-STA',
        '-Command',
        r'Add-Type -AssemblyName System.Windows.Forms,System.Drawing; $i=[System.Drawing.Image]::FromFile($env:STC_IMG); [System.Windows.Forms.Clipboard]::SetImage($i); $i.Dispose()',
      ], environment: {'STC_IMG': file.path});
      return res.exitCode == 0;
    } finally {
      await dir.delete(recursive: true);
    }
  }

  Future<void> _copyImage({bool search = false}) async {
    if (!await _imageToClipboard()) {
      if (!_disposed) setState(() => status = 'Couldn\'t copy the image');
      return;
    }
    if (search) {
      if (_disposed) return;
      setState(() => status = 'Image copied. On the page that opens, click the camera icon, then press Ctrl+V.');
      await Future.delayed(const Duration(seconds: 3));
    }
    await widget.onClose();
    if (search) await Process.run('rundll32', ['url.dll,FileProtocolHandler', 'https://images.google.com/']);
  }

  Future<void> _copyBoxText() async {
    final b = _box!;
    final lines = <int, List<String>>{};
    for (final w in model.words) {
      if (b.contains(w.rect.center)) (lines[w.line] ??= []).add(w.text);
    }
    if (lines.isEmpty) {
      setState(() => status = 'No text in this box');
      return;
    }
    await Clipboard.setData(ClipboardData(text: lines.values.map((l) => l.join(' ')).join('\n')));
    await widget.onClose();
  }

  Future<void> _saveImage() async {
    final source = _wholeFile;
    final png = source == null ? await _boxPng() : await File(source).readAsBytes();
    final name = source == null ? 'selection.png' : 'selection.${source.split('.').last}';
    final close = widget.onClose;
    await close();
    final path = await FilePicker.platform.saveFile(dialogTitle: 'Save image', fileName: name);
    if (path != null) await File(path).writeAsBytes(png);
  }

  Future<void> _copy() async {
    final t = model.selectedText();
    if (t == null) return;
    await Clipboard.setData(ClipboardData(text: t));
    await widget.onClose();
  }

  void _translate() {
    final t = model.selectedText();
    if (t == null) return;
    setState(() => anchor = null);
    sheet.translate(t);
  }

  /// Hands the text to the system's share (the sharing options Windows offers for text); if that is not
  /// available, opens a new e-mail with the text in it.
  Future<void> _share() async {
    final t = model.selectedText();
    if (t == null) return;
    final close = widget.onClose;
    await close(); // back to the desktop first, like the Android app
    try {
      await Share.share(t);
    } catch (_) {
      final body = Uri.encodeComponent(t.length > 1500 ? t.substring(0, 1500) : t); // mailto links have a length limit
      await Process.run('rundll32', ['url.dll,FileProtocolHandler', 'mailto:?body=$body']);
    }
  }

  /// Saves the text as a .txt file.
  Future<void> _save() async {
    final t = model.selectedText();
    if (t == null) return;
    final close = widget.onClose;
    await close();
    final path = await FilePicker.platform.saveFile(dialogTitle: 'Save text', fileName: 'text.txt');
    if (path != null) await File(path).writeAsString(t);
  }

  void _closeQr() {
    _server?.close(force: true);
    _server = null;
    if (!_disposed) {
      setState(() {
        _qr = null;
        _online = null;
      });
    }
  }

  Future<void> _qrText() async {
    final t = model.selectedText();
    if (t == null) return;
    final bytes = utf8.encode(t);
    if (bytes.length <= 800) {
      setState(() {
        _online = null;
        _qr = t;
        _qrNote = 'Scan to get the text. Click to close.';
      });
    } else {
      await _serve(bytes, ContentType('text', 'plain', charset: 'utf-8'), 'selection.txt');
    }
  }

  /// The untouched source file when the box covers the whole opened image, else null.
  String? get _wholeFile {
    final b = _box;
    if (b == null || b.left > 1 || b.top > 1 || b.right < widget.image.width - 1 || b.bottom < widget.image.height - 1) {
      return null;
    }
    return widget.original;
  }

  Future<void> _qrImage() async {
    final path = _wholeFile;
    if (path == null) return _serve(await _boxPng(), ContentType('image', 'png'), 'selection.png');
    final ext = path.split('.').last.toLowerCase();
    final sub = ext == 'jpg' ? 'jpeg' : ext;
    await _serve(await File(path).readAsBytes(), ContentType('image', sub), 'selection.$ext');
  }

  /// Serves the content on the local network only while the QR code is shown.
  Future<void> _serve(List<int> data, ContentType type, String name) async {
    final all = await NetworkInterface.list(type: InternetAddressType.IPv4);
    final virtual = RegExp(r'vEthernet|Virtual|VMware|Loopback|WSL', caseSensitive: false);
    final real = all.where((n) => !virtual.hasMatch(n.name)).toList()
      ..sort((a, b) => (b.name.contains('Wi-Fi') ? 1 : 0) - (a.name.contains('Wi-Fi') ? 1 : 0));
    if (real.isEmpty) {
      await _upload(data, type, name);
      return;
    }
    _server?.close(force: true);
    final server = await HttpServer.bind(InternetAddress.anyIPv4, 0);
    if (_disposed) {
      await server.close(force: true);
      return;
    }
    _server = server;
    final r = math.Random.secure();
    final path = '/${List.generate(32, (_) => r.nextInt(16).toRadixString(16)).join()}';
    server.listen((q) async {
      if (q.uri.path == path) {
        q.response.headers.contentType = type;
        q.response.headers.set('content-disposition', 'attachment; filename="$name"');
        q.response.add(data);
      } else {
        q.response.statusCode = 404;
      }
      await q.response.close();
    });
    setState(() {
      _online = () => _upload(data, type, name);
      _qr = 'http://${real.first.addresses.first.address}:${server.port}$path';
      _qrNote = 'Scan on a device on the same network to download. Click to close.';
    });
  }

  /// Temporary public upload (Litterbox, 1 hour); runs only after the user asks for it.
  Future<void> _upload(List<int> data, ContentType type, String name) async {
    final ok = await showDialog<bool>(
      context: context,
      builder: (c) => AlertDialog(
        content: const Text('Upload to litterbox.catbox.moe? Anyone with the link can open it for 1 hour.'),
        actions: [
          TextButton(onPressed: () => Navigator.pop(c, false), child: const Text('Cancel')),
          TextButton(onPressed: () => Navigator.pop(c, true), child: const Text('Upload')),
        ],
      ),
    );
    if (ok != true || _disposed) return;
    _closeQr();
    setState(() => status = 'Uploading...');
    final client = HttpClient()..userAgent = 'ScreenTextCopy';
    String? url;
    try {
      final edge = 'stc${DateTime.now().microsecondsSinceEpoch}';
      final req = await client.postUrl(Uri.parse('https://litterbox.catbox.moe/resources/internals/api.php'));
      req.headers.set('content-type', 'multipart/form-data; boundary=$edge');
      final head = StringBuffer();
      for (final f in {'reqtype': 'fileupload', 'time': '1h'}.entries) {
        head.write('--$edge\r\nContent-Disposition: form-data; name="${f.key}"\r\n\r\n${f.value}\r\n');
      }
      head.write('--$edge\r\nContent-Disposition: form-data; name="fileToUpload"; filename="$name"\r\nContent-Type: ${type.mimeType}\r\n\r\n');
      req.add(utf8.encode(head.toString()));
      req.add(data);
      req.add(utf8.encode('\r\n--$edge--\r\n'));
      final res = await req.close().timeout(const Duration(seconds: 60));
      final body = (await res.transform(utf8.decoder).join()).trim();
      if (res.statusCode == 200 && body.startsWith('https://')) url = body;
    } on Exception {
      url = null;
    } finally {
      client.close();
    }
    if (_disposed) return;
    setState(() {
      status = url == null ? 'Upload failed' : null;
      _qr = url;
      _qrNote = 'Scan from any network. Link lasts 1 hour. Click to close.';
    });
  }

  void _selectFull() {
    final f = fit;
    if (f == null) return;
    setState(() {
      model.a = -1;
      model.b = -1;
      _boxStart = null;
      _box = Rect.fromLTWH(0, 0, widget.image.width.toDouble(), widget.image.height.toDouble());
      anchor = f.toView(_box!);
    });
  }

  void _selectAll() {
    final f = fit;
    setState(() {
      _box = null;
      _boxStart = null;
      model.selectAll();
      anchor = f == null ? null : model.bounds(f);
    });
    _selectionChanged();
  }

  @override
  Widget build(BuildContext context) {
    final img = widget.image;
    final imgSize = Size(img.width.toDouble(), img.height.toDouble());
    return Focus(
      autofocus: true,
      onKeyEvent: (node, event) {
        if (event is KeyDownEvent && event.logicalKey == LogicalKeyboardKey.escape) {
          widget.onClose();
          return KeyEventResult.handled;
        }
        return KeyEventResult.ignored;
      },
      child: Material(
        color: Colors.black,
        child: LayoutBuilder(builder: (context, cons) {
          final f = fit = Fit.of(imgSize, cons.biggest);
          return Stack(children: [
            Positioned.fill(
              child: Listener(
                behavior: HitTestBehavior.opaque,
                onPointerDown: (e) => _down(e.localPosition),
                onPointerMove: (e) => _move(e.localPosition),
                onPointerUp: (_) => _up(),
                onPointerCancel: (_) => _up(),
                child: CustomPaint(painter: _SelectionPainter(img, model, f, _box), size: Size.infinite),
              ),
            ),
            if (status != null)
              Positioned(
                top: 120,
                left: 0,
                right: 0,
                child: Center(child: _StatusChip(status!)),
              ),
            if (anchor != null)
              Positioned.fill(
                child: CustomSingleChildLayout(
                  delegate: PillLayout(anchor!),
                  child: PillToolbar(actions: _box != null
                      ? [
                          ('Copy image', _copyImage),
                          ('Copy text', _copyBoxText),
                          ('Search image', () => _copyImage(search: true)),
                          ('Save', _saveImage),
                          ('QR', _qrImage),
                          ('Full screen', _selectFull),
                        ]
                      : [
                    ('Copy', _copy),
                    ('Search', _search),
                    ('Translate', _translate),
                    ('Share', _share),
                    ('QR', _qrText),
                    ('Save', _save),
                    ('Select all', _selectAll),
                    ('Full screen', _selectFull),
                  ]),
                ),
              ),
            Positioned(top: 12, right: 12, child: _CloseChip(onTap: widget.onClose)),
            Positioned(left: 0, right: 0, bottom: 0, child: TranslationSheet(c: sheet)),
            if (_qr != null)
              Positioned.fill(
                child: GestureDetector(
                  onTap: _closeQr,
                  child: ColoredBox(
                    color: const Color(0xEE000000),
                    child: Column(mainAxisAlignment: MainAxisAlignment.center, children: [
                      QrImageView(data: _qr!, size: 300, backgroundColor: Colors.white),
                      const SizedBox(height: 16),
                      Text(_qrNote, style: const TextStyle(fontSize: 14, color: kFg)),
                      if (_online != null)
                        TextButton(onPressed: _online, child: const Text('Any network: upload (1 hour)')),
                    ]),
                  ),
                ),
              ),
          ]);
        }),
      ),
    );
  }
}

class _SelectionPainter extends CustomPainter {
  _SelectionPainter(this.image, this.model, this.fit, this.box);
  final Rect? box;
  final ui.Image image;
  final SelectionModel model;
  final Fit fit;

  static final Paint _dim = Paint()..color = const Color(0x55000000);
  static final Paint _outline = Paint()
    ..style = PaintingStyle.stroke
    ..color = const Color(0x66FFFFFF)
    ..strokeWidth = 1;
  static final Paint _fill = Paint()..color = const Color(0x993F8CFF);

  @override
  void paint(Canvas canvas, Size size) {
    final dst = Rect.fromLTWH(fit.ox, fit.oy, image.width * fit.scale, image.height * fit.scale);
    canvas.drawImageRect(image, Rect.fromLTWH(0, 0, image.width.toDouble(), image.height.toDouble()), dst,
        Paint()..filterQuality = FilterQuality.medium);
    canvas.drawRect(dst, _dim);
    for (var i = 0; i < model.words.length; i++) {
      canvas.drawRect(fit.toView(model.words[i].rect), model.inSelection(i) ? _fill : _outline);
    }
    if (box != null) {
      canvas.drawRect(fit.toView(box!), Paint()
        ..style = PaintingStyle.stroke
        ..color = Colors.white
        ..strokeWidth = 2);
    }
  }

  @override
  bool shouldRepaint(covariant _SelectionPainter old) => true;
}

class _StatusChip extends StatelessWidget {
  const _StatusChip(this.text);
  final String text;

  @override
  Widget build(BuildContext context) => Material(
        color: const Color(0xDD202124),
        elevation: 8,
        shape: const StadiumBorder(),
        child: Padding(
          padding: const EdgeInsets.symmetric(horizontal: 18, vertical: 10),
          child: Text(text, style: const TextStyle(fontSize: 16, color: Colors.white)),
        ),
      );
}

class _CloseChip extends StatelessWidget {
  const _CloseChip({required this.onTap});
  final Future<void> Function() onTap;

  @override
  Widget build(BuildContext context) => Material(
        color: const Color(0xDD202124),
        shape: const StadiumBorder(),
        clipBehavior: Clip.antiAlias,
        child: InkWell(
          onTap: onTap,
          child: const Padding(
            padding: EdgeInsets.symmetric(horizontal: 14, vertical: 8),
            child: Text('Close  (Esc)', style: TextStyle(fontSize: 14, color: kFg)),
          ),
        ),
      );
}

// ===== settings.dart =====
/// Two small settings kept on this PC: the translation language and whether online translation was allowed.
class Settings {
  static Map<String, dynamic> _m = {};
  static File? _file;

  static Future<void> load() async {
    final base = Platform.environment['APPDATA'] ?? Directory.systemTemp.path;
    final dir = Directory('$base\\ScreenTextCopy');
    try {
      await dir.create(recursive: true);
      _file = File('${dir.path}\\settings.json');
      if (await _file!.exists()) {
        final j = jsonDecode(await _file!.readAsString());
        if (j is Map<String, dynamic>) _m = j;
      }
    } catch (_) {
      _m = {};
    }
  }

  static String get target {
    final t = _m['target'];
    return t is String && kLanguages.containsKey(t) ? t : defaultTarget();
  }

  static set target(String v) {
    _m['target'] = v;
    _save();
  }

  static bool get consent => _m['consent'] == true;

  static set consent(bool v) {
    _m['consent'] = v;
    _save();
  }

  static void _save() {
    final f = _file;
    if (f == null) return;
    unawaited(f.writeAsString(jsonEncode(_m)).then((_) {}, onError: (_) {}));
  }
}

// ===== sheet.dart =====
const Color kSheetBg = Color(0xFF202124);
const Color kFg = Color(0xFFE8EAED);
const Color kDim = Color(0xFF9AA0A6);
const Color kAccent = Color(0xFF8AB4F8);

enum SheetMode { hidden, preview, consent, result }

/// State of the bottom sheet. While the user drags it shows the selected text live (preview);
/// after Translate it shows the text and its translation. Tap the handle to minimize / restore.
class SheetController extends ChangeNotifier {
  SheetMode mode = SheetMode.hidden;
  bool collapsed = false, pickerOpen = false, copied = false;
  String previewText = '', original = '', langLabel = '', body = '';
  String? translated;
  int _gen = 0; // bumped on every change: late replies from an older request are dropped
  bool _disposed = false;

  void onSelectedText(String? t) => t == null ? dismiss() : preview(t);

  void preview(String t) {
    _gen++;
    previewText = t;
    mode = SheetMode.preview;
    pickerOpen = false;
    _notify();
  }

  void dismiss() {
    _gen++;
    mode = SheetMode.hidden;
    pickerOpen = false;
    _notify();
  }

  void setCollapsed(bool c) {
    collapsed = c;
    _notify();
  }

  void translate(String t) {
    collapsed = false; // the user asked for a result: open the sheet
    original = t;
    pickerOpen = false;
    if (!Settings.consent) {
      _gen++;
      mode = SheetMode.consent;
      langLabel = 'Online translation';
      body = 'Translate sends the text you selected to the MyMemory translation service over the internet. '
          'Nothing else is sent. Reading and copying text stay on this PC.';
      _notify();
      return;
    }
    mode = SheetMode.result;
    _run();
  }

  void allow() {
    Settings.consent = true;
    translate(original);
  }

  void togglePicker() {
    pickerOpen = !pickerOpen;
    _notify();
  }

  void setTarget(String code) {
    Settings.target = code;
    pickerOpen = false;
    _run();
  }

  Future<void> copy() async {
    final t = translated;
    if (t == null) return;
    await Clipboard.setData(ClipboardData(text: t));
    copied = true;
    _notify();
    Timer(const Duration(milliseconds: 1500), () {
      copied = false;
      _notify();
    });
  }

  Future<void> _run() async {
    final g = ++_gen;
    translated = null;
    body = 'Translating…';
    langLabel = 'Detecting language…';
    _notify();
    try {
      final r = await translateText(reflow(original), Settings.target);
      if (g != _gen) return;
      translated = r.text;
      body = r.text;
      langLabel = '${r.source.isEmpty ? '' : '${languageName(r.source)} → '}${languageName(r.target)}  ▾';
    } catch (e) {
      if (g != _gen) return;
      langLabel = '→ ${languageName(Settings.target)}  ▾';
      body = translateErrorMessage(e);
    }
    _notify();
  }

  void _notify() {
    if (!_disposed) notifyListeners();
  }

  @override
  void dispose() {
    _disposed = true;
    super.dispose();
  }
}

class TranslationSheet extends StatelessWidget {
  const TranslationSheet({super.key, required this.c});
  final SheetController c;

  @override
  Widget build(BuildContext context) {
    final maxH = MediaQuery.of(context).size.height * 0.25;
    return AnimatedBuilder(
      animation: c,
      builder: (context, _) {
        if (c.mode == SheetMode.hidden) return const SizedBox.shrink();
        return Material(
          color: kSheetBg,
          elevation: 16,
          borderRadius: const BorderRadius.vertical(top: Radius.circular(24)),
          child: Padding(
            padding: const EdgeInsets.fromLTRB(16, 0, 16, 4),
            child: Column(
              mainAxisSize: MainAxisSize.min,
              crossAxisAlignment: CrossAxisAlignment.stretch,
              children: [
                _handle(),
                if (!c.collapsed) ..._content(maxH),
              ],
            ),
          ),
        );
      },
    );
  }

  /// Tap the handle, or swipe it down / up, to minimize / restore the sheet.
  Widget _handle() => GestureDetector(
        behavior: HitTestBehavior.opaque,
        onTap: () => c.setCollapsed(!c.collapsed),
        onVerticalDragEnd: (d) {
          final v = d.primaryVelocity ?? 0;
          if (v > 100) c.setCollapsed(true);
          if (v < -100) c.setCollapsed(false);
        },
        child: SizedBox(
          height: 28,
          child: Center(
            child: Container(
              width: 44,
              height: 5,
              decoration: BoxDecoration(color: const Color(0xFF808489), borderRadius: BorderRadius.circular(3)),
            ),
          ),
        ),
      );

  List<Widget> _content(double maxH) {
    switch (c.mode) {
      case SheetMode.preview:
        return [
          ConstrainedBox(
            constraints: BoxConstraints(maxHeight: maxH),
            child: SingleChildScrollView(child: Text(c.previewText, style: const TextStyle(fontSize: 18, color: kFg))),
          ),
          const SizedBox(height: 12),
        ];
      case SheetMode.consent:
        return [
          _label(c.langLabel),
          _original(),
          Text(c.body, style: const TextStyle(fontSize: 16, color: kFg)),
          _actions([('Not now', c.dismiss), ('Allow', c.allow)]),
        ];
      case SheetMode.result:
        if (c.pickerOpen) {
          return [
            _label(c.langLabel),
            SizedBox(
              height: math.min(maxH * 2, 320.0),
              child: ListView(children: [
                for (final code in sortedLanguageCodes)
                  InkWell(
                    onTap: () => c.setTarget(code),
                    child: Padding(
                      padding: const EdgeInsets.symmetric(vertical: 10),
                      child: Text(languageName(code),
                          style: TextStyle(fontSize: 16, color: code == Settings.target ? kAccent : kFg)),
                    ),
                  ),
              ]),
            ),
          ];
        }
        return [
          _label(c.langLabel),
          _original(),
          ConstrainedBox(
            constraints: BoxConstraints(maxHeight: maxH),
            child: SingleChildScrollView(child: Text(c.body, style: const TextStyle(fontSize: 20, color: kFg))),
          ),
          _actions([(c.copied ? 'Copied' : 'Copy', c.copy), ('Close', c.dismiss)]),
        ];
      case SheetMode.hidden:
        return const [];
    }
  }

  Widget _label(String t) => InkWell(
        onTap: c.mode == SheetMode.result ? c.togglePicker : null,
        child: Padding(
          padding: const EdgeInsets.only(top: 4, bottom: 8),
          child: Text(t, style: const TextStyle(fontSize: 14, color: kAccent)),
        ),
      );

  Widget _original() => Padding(
        padding: const EdgeInsets.only(bottom: 8),
        child: Text(c.original, maxLines: 3, overflow: TextOverflow.ellipsis, style: const TextStyle(fontSize: 14, color: kDim)),
      );

  Widget _actions(List<(String, VoidCallback)> items) => Row(
        mainAxisAlignment: MainAxisAlignment.end,
        children: [
          for (final (label, onTap) in items)
            TextButton(
              onPressed: onTap,
              style: TextButton.styleFrom(foregroundColor: kAccent, minimumSize: const Size(48, 48)),
              child: Text(label),
            ),
        ],
      );
}

// ===== text_prep.dart =====
/// Pure text helpers, identical in behaviour to the Android app's TextPrep.kt.

const String _sentenceEnd = '.!?:;।॥。！？'; // includes the Devanagari danda and CJK stops
const String _breaks = '.!?;, ।。';

/// Chinese/Japanese are written without spaces between words. [ch] is one character.
bool isCjk(String ch) {
  if (ch.isEmpty) return false;
  final c = ch.runes.first;
  return (c >= 0x4E00 && c <= 0x9FFF) || // Han
      (c >= 0x3400 && c <= 0x4DBF) ||
      (c >= 0x3040 && c <= 0x309F) || // Hiragana
      (c >= 0x30A0 && c <= 0x30FF) || // Katakana
      (c >= 0x3000 && c <= 0x303F) || // CJK punctuation
      (c >= 0xFF00 && c <= 0xFFEF); // full-width forms
}

/// OCR returns one text line per visual line, so a wrapped sentence arrives cut in the middle.
/// Translators do much better on whole sentences: glue lines together unless the previous line
/// ended a sentence (then the line break is kept).
String reflow(String s) {
  final sb = StringBuffer();
  var last = '';
  for (final raw in s.split('\n')) {
    final line = raw.trim();
    if (line.isEmpty) continue;
    if (last.isNotEmpty) {
      if (_sentenceEnd.contains(last)) {
        sb.write('\n');
      } else if (isCjk(last) && isCjk(line.substring(0, 1))) {
        // no space between CJK characters
      } else {
        sb.write(' ');
      }
    }
    sb.write(line);
    last = line.substring(line.length - 1);
  }
  return sb.toString();
}

int _lastBreak(String s, int from) {
  for (var i = math.min(from, s.length - 1); i >= 0; i--) {
    if (_breaks.contains(s[i])) return i;
  }
  return -1;
}

/// Splits [s] into pieces of at most [max] characters, preferably at line breaks
/// (MyMemory accepts about 500 characters per request).
List<String> chunks(String s, [int max = 450]) {
  final out = <String>[];
  final cur = StringBuffer();
  void flush() {
    if (cur.isNotEmpty) {
      out.add(cur.toString());
      cur.clear();
    }
  }

  for (final line in s.split('\n')) {
    var rest = line;
    while (rest.length > max) {
      flush();
      var cut = _lastBreak(rest, max - 1); // cut at punctuation or a space if possible
      if (cut < max ~/ 4) cut = max - 1;
      out.add(rest.substring(0, cut + 1));
      rest = rest.substring(cut + 1);
    }
    if (cur.isNotEmpty && cur.length + 1 + rest.length > max) flush();
    if (cur.isNotEmpty) cur.write('\n');
    cur.write(rest);
  }
  flush();
  return out;
}
