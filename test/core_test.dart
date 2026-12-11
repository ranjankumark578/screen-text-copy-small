import 'dart:typed_data';
import 'dart:ui';

import 'package:flutter_test/flutter_test.dart';
import 'package:screen_text_copy/main.dart';

void main() {
  group('reflow', () {
    test('wrapped sentence is joined', () => expect(reflow('The quick brown\nfox jumps over\nthe lazy dog.'), 'The quick brown fox jumps over the lazy dog.'));
    test('sentence end keeps the break', () => expect(reflow('First sentence.\nSecond one'), 'First sentence.\nSecond one'));
    test('hindi danda keeps the break', () => expect(reflow('यह एक वाक्य है।\nयह दूसरा है'), 'यह एक वाक्य है।\nयह दूसरा है'));
    test('hindi wrapped is joined', () => expect(reflow('मेरा नाम\nराज है'), 'मेरा नाम राज है'));
    test('nepali wrapped is joined', () => expect(reflow('म नेपाल\nबाट आएको हुँ'), 'म नेपाल बाट आएको हुँ'));
    test('cjk joined without space', () => expect(reflow('今日は天気\nがいいです'), '今日は天気がいいです'));
    test('blank lines dropped', () => expect(reflow('a\n\n  b  \n'), 'a b'));
    test('empty', () => expect(reflow(''), ''));
  });

  group('isCjk', () {
    test('han', () => expect(isCjk('今'), true));
    test('kana', () => expect(isCjk('の'), true));
    test('latin', () => expect(isCjk('a'), false));
    test('devanagari', () => expect(isCjk('न'), false));
    test('hangul uses spaces', () => expect(isCjk('한'), false));
  });

  group('chunks', () {
    test('short stays whole', () => expect(chunks('abc\ndef'), ['abc\ndef']));
    test('splits at line breaks', () => expect(chunks('aaaa\nbbbb\ncccc', 9), ['aaaa\nbbbb', 'cccc']));
    test('long line hard split', () => expect(chunks('x' * 25, 10), ['x' * 10, 'x' * 10, 'x' * 5]));
    test('empty input', () => expect(chunks('', 10), isEmpty));
    test('long line: within limit, nothing lost, cut after a break', () {
      final s = 'Hello there friend. ${'word ' * 10}';
      final c = chunks(s, 30);
      expect(c.every((p) => p.length <= 30), true);
      expect(c.join(), s);
      expect(c.take(c.length - 1).every((p) => '.!?;, '.contains(p[p.length - 1])), true);
    });
    test('big text stays within 450 and loses nothing', () {
      final big = List.generate(2000, (i) => 'line number $i of the text').join('\n');
      final c = chunks(big);
      expect(c.every((p) => p.length <= 450), true);
      expect(c.join('\n'), big);
    });
  });

  group('MyMemory', () {
    test('ok response', () {
      final p = parseMyMemory('{"responseData":{"translatedText":"Hello, my name is Raj.","match":0.98},"responseStatus":200}');
      expect([p.text, p.source, p.status], ['Hello, my name is Raj.', '', 200]);
    });
    test('detected language', () => expect(parseMyMemory('{"responseData":{"translatedText":"Hi","detectedLanguage":"hi-IN"},"responseStatus":200}').source, 'hi-IN'));
    test('status as string', () => expect(parseMyMemory('{"responseData":{"translatedText":"x"},"responseStatus":"403"}').status, 403));
    test('quota warning becomes 429', () => expect(parseMyMemory('{"responseData":{"translatedText":"MYMEMORY WARNING: YOU USED ALL AVAILABLE FREE TRANSLATIONS FOR TODAY."},"responseStatus":200}').status, 429));
    test('html entities decoded', () => expect(parseMyMemory('{"responseData":{"translatedText":"It&#39;s &quot;fine&quot; &amp; &lt;ok&gt;"},"responseStatus":200}').text, 'It\'s "fine" & <ok>'));
    test('unicode text', () => expect(parseMyMemory('{"responseData":{"translatedText":"\\u0928\\u092e\\u0938\\u094d\\u0924\\u0947"},"responseStatus":200}').text, 'नमस्ते'));
    test('null detectedLanguage', () => expect(parseMyMemory('{"responseData":{"translatedText":"a","detectedLanguage":null},"responseStatus":200}').source, ''));
    for (final bad in ['', '<html>503</html>', '{"responseData":{"transl', '[1]', '{"responseStatus":200}', '{"responseData":{},"responseStatus":200}']) {
      test('rejects "$bad"', () => expect(() => parseMyMemory(bad), throwsA(isA<ParseError>())));
    }
    test('error messages', () {
      expect(translateErrorMessage(const ServiceError(429)), contains('limit'));
      expect(translateErrorMessage(const HttpError(503)), contains('503'));
    });
  });

  group('languages', () {
    test('nepali offered', () => expect(kLanguages.containsKey('ne'), true));
    test('default follows the system language', () {
      expect(defaultTarget('ne_NP'), 'ne');
      expect(defaultTarget('zh_CN'), 'zh-CN');
      expect(defaultTarget('xx_YY'), 'en');
    });
    test('name falls back to base code and then the code itself', () {
      expect(languageName('hi-IN'), 'Hindi');
      expect(languageName('???'), '???');
    });
  });

  group('selection', () {
    SelectionModel sel(List<Word> ws, int a, int b) {
      final m = SelectionModel();
      m.words = ws;
      m.a = a;
      m.b = b;
      return m;
    }

    final words = [
      Word('Hello', const Rect.fromLTWH(0, 0, 50, 10), 0),
      Word('world', const Rect.fromLTWH(60, 0, 50, 10), 0),
      Word('next', const Rect.fromLTWH(0, 20, 40, 10), 1),
      Word('今日', const Rect.fromLTWH(0, 40, 20, 10), 2),
      Word('は', const Rect.fromLTWH(22, 40, 10, 10), 2),
    ];
    test('text across lines', () {
      final m = sel(words, 0, 2);
      expect(m.selectedText(), 'Hello world\nnext');
    });
    test('reverse drag gives the same text', () {
      final m = sel(words, 2, 0);
      expect(m.selectedText(), 'Hello world\nnext');
    });
    test('cjk words join without a space', () {
      final m = sel(words, 3, 4);
      expect(m.selectedText(), '今日は');
    });
    test('nothing selected', () => expect(sel(words, -1, -1).selectedText(), isNull));
    test('hit finds the nearest word within the slop', () {
      final m = sel(words, -1, -1);
      expect(m.hit(const Offset(5, 5), 10), 0);
      expect(m.hit(const Offset(55, 5), 10), 0); // between words, closer to the first
      expect(m.hit(const Offset(300, 300), 10), -1);
    });
    test('late words are ignored once selecting', () {
      final m = sel(words, 0, -1);
      expect(m.setWords(const []), false);
      expect(m.words.length, 5);
    });
    test('bounds is the union in view space', () {
      final m = sel(words, 0, 1);
      expect(m.bounds(const Fit(2, 10, 20)), const Rect.fromLTRB(10, 20, 230, 40));
    });
    test('fit centers and keeps the aspect', () {
      final f = Fit.of(const Size(100, 50), const Size(200, 200));
      expect([f.scale, f.ox, f.oy], [2.0, 0.0, 50.0]);
    });
  });

  group('tsv', () {
    const tsv = 'level\tpage_num\tblock_num\tpar_num\tline_num\tword_num\tleft\ttop\twidth\theight\tconf\ttext\r\n'
        '1\t1\t0\t0\t0\t0\t0\t0\t800\t600\t-1\t\r\n'
        '5\t1\t1\t1\t1\t1\t10\t20\t50\t12\t96.5\tHello\r\n'
        '5\t1\t1\t1\t1\t2\t70\t20\t50\t12\t91\tworld\r\n'
        '5\t1\t1\t1\t2\t1\t10\t40\t60\t12\t88\tnext\r\n'
        '5\t1\t2\t1\t1\t1\t10\t80\t60\t12\t12\tnoise\r\n'
        '5\t1\t2\t1\t1\t2\t80\t80\t60\t12\t90\t \r\n';
    test('words, lines and confidence filter', () {
      final r = parseTsv(tsv);
      expect(r.words.map((w) => w.text).toList(), ['Hello', 'world', 'next']);
      expect(r.words.map((w) => w.line).toList(), [0, 0, 1]);
      expect(r.words.first.rect, const Rect.fromLTWH(10, 20, 50, 12));
      expect(r.score, closeTo(0.965 * 5 + 0.91 * 5 + 0.88 * 4, 1e-9));
    });
    test('empty and header-only input', () {
      expect(parseTsv('').words, isEmpty);
      expect(parseTsv('level\tpage_num\n').words, isEmpty);
    });
  });

  group('enhance', () {
    int px(int v) => 0xFF000000 | (v << 16) | (v << 8) | v;
    Uint8List rgba(List<int> grays) {
      final b = Uint8List(grays.length * 4);
      for (var i = 0; i < grays.length; i++) {
        b[4 * i] = grays[i];
        b[4 * i + 1] = grays[i];
        b[4 * i + 2] = grays[i];
        b[4 * i + 3] = 255;
      }
      return b;
    }

    test('a blurry low-contrast edge becomes high-contrast and sharper', () {
      const w = 60, h = 20;
      final g = List.generate(w * h, (i) {
        final x = i % w;
        return x < 24 ? 110 : (x > 36 ? 150 : 110 + (x - 24) * 40 ~/ 12);
      });
      final out = enhanceRgba(rgba(g), w, h);
      int at(Uint8List a, int x) => a[4 * (10 * w + x)];
      final inB = rgba(g);
      expect(at(out, 50) - at(out, 5), greaterThan((at(inB, 50) - at(inB, 5)) * 4));
      int step(Uint8List a) => List.generate(w - 1, (i) => (at(a, i + 1) - at(a, i)).abs()).reduce((p, q) => p > q ? p : q);
      expect(step(out), greaterThan(step(inB) * 4));
      expect(out.length, inB.length);
    });
    test('a flat image is left alone', () {
      final out = enhanceRgba(rgba(List.filled(400, 128)), 20, 20);
      for (var i = 0; i < 400; i++) {
        expect(out[4 * i], 128);
        expect(out[4 * i + 3], 255);
      }
    });
    // px() above is only a readability helper for future tests
    test('helper', () => expect(px(1), 0xFF010101));
  });
}
