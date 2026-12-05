(function () {
  'use strict';
  var plugin = window.Capacitor && window.Capacitor.Plugins && window.Capacitor.Plugins.Cleaner;
  var $ = function (id) { return document.getElementById(id); };

  // cat: [title, note, selected by default]
  var CATS = {
    cache: ['کش برنامه‌ها', 'فایل‌های موقت برنامه‌ها که دوباره ساخته می‌شوند.', true],
    temp: ['فایل‌های موقت و گزارش', 'فایل‌های tmp و log.', true],
    thumbs: ['تصاویر بندانگشتی', 'گالری دوباره آن‌ها را می‌سازد.', true],
    empty: ['پوشه‌های خالی', 'حجمی ندارند؛ فقط مرتب‌سازی.', false],
    apk: ['فایل‌های نصب (APK)', 'اگر دیگر لازمشان ندارید.', false],
    status: ['استوری‌های واتساپ', 'استوری‌هایی که روی گوشی ذخیره شده.', false],
    sent: ['رسانه‌ی ارسالی واتساپ', 'قبل از حذف بررسی کنید.', false],
    dup: ['فایل‌های تکراری', 'محتوای کاملاً یکسان؛ یک نسخه همیشه نگه داشته می‌شود.', false],
    big: ['فایل‌های حجیم', 'فایل شخصی هستند؛ با دقت انتخاب کنید.', false],
    download: ['پوشه‌ی دانلود', 'فایل شخصی هستند؛ با دقت انتخاب کنید.', false]
  };
  var items = [], selected = new Set(), apps = null, info = null, scanned = false, working = false, tab = 'home';

  function fmt(b) {
    b = Number(b) || 0;
    var u = ['بایت', 'کیلوبایت', 'مگابایت', 'گیگابایت'], i = 0;
    while (b >= 1024 && i < 3) { b /= 1024; i++; }
    return num(i < 2 ? Math.round(b) : Math.round(b * 10) / 10) + ' ' + u[i];
  }
  function num(n) { return Number(n).toLocaleString('fa-IR'); }
  // All text from the device goes through textContent, never innerHTML.
  function el(tag, cls, text) {
    var e = document.createElement(tag);
    if (cls) e.className = cls;
    if (text !== undefined) e.textContent = text;
    return e;
  }
  function button(text, fn, cls) { var b = el('button', cls, text); b.onclick = fn; return b; }
  function toast(t) {
    $('toast').textContent = t; $('toast').hidden = false;
    clearTimeout(toast.timer); toast.timer = setTimeout(function () { $('toast').hidden = true; }, 3500);
  }
  function call(name, args) {
    if (!plugin) return Promise.reject(new Error('فقط داخل برنامه‌ی نصب‌شده کار می‌کند'));
    return plugin[name](args || {});
  }
  function fail(e) { toast((e && e.message) || 'خطای ناشناخته'); }
  function busy(text, job) {
    if (working) return;
    working = true; $('busyText').textContent = text; $('busy').hidden = false;
    var done = function () { working = false; $('busy').hidden = true; };
    job().then(done, function (e) { done(); fail(e); });
  }
  function screen(type, pkg) { call('openScreen', { type: type, pkg: pkg || '' }).catch(fail); }

  function refresh() {
    return Promise.all([call('deviceInfo'), call('checkPermission')]).then(function (r) {
      info = r[0];
      var used = info.total - info.free, p = info.total ? Math.round(used / info.total * 100) : 0;
      $('pct').textContent = num(p) + '٪';
      $('arc').style.strokeDashoffset = 326.7 * (1 - p / 100);
      $('storeLine').textContent = fmt(info.free) + ' خالی از ' + fmt(info.total);
      var rp = info.ramTotal ? (info.ramTotal - info.ramFree) / info.ramTotal * 100 : 0;
      $('ramLine').textContent = fmt(info.ramFree) + ' آزاد از ' + fmt(info.ramTotal);
      $('ramBar').style.width = rp + '%';
      $('permCard').hidden = r[1].granted;
      $('scanBtn').hidden = !r[1].granted;
      $('usageCard').hidden = info.usageAccess || info.sdk < 26;
      renderHealth();
    });
  }

  function scan() {
    busy('در حال اسکن… ممکن است چند دقیقه طول بکشد', function () {
      return call('scan').then(function (r) {
        items = r.items.sort(function (a, b) { return b.bytes - a.bytes; });
        selected = new Set(items.filter(function (i) { return CATS[i.cat][2]; }).map(function (i) { return i.path; }));
        scanned = true; renderFiles(); show('files'); renderHealth();
      });
    });
  }

  function sum(list) { return list.reduce(function (a, i) { return a + Number(i.bytes); }, 0); }
  function updateBar() {
    var chosen = items.filter(function (i) { return selected.has(i.path); });
    $('cleanBar').hidden = tab !== 'files' || !chosen.length;
    $('cleanBtn').textContent = 'پاک‌سازی ' + num(chosen.length) + ' مورد (' + fmt(sum(chosen)) + ')';
  }

  function renderFiles(openCat) {
    var box = $('groups'); box.textContent = '';
    Object.keys(CATS).forEach(function (cat) {
      var list = items.filter(function (i) { return i.cat === cat; });
      if (!list.length) return;
      var d = el('details', 'card'), s = el('summary');
      d.open = cat === openCat;
      s.appendChild(el('span', '', CATS[cat][0] + ' (' + num(list.length) + ')'));
      s.appendChild(el('span', 'size', fmt(sum(list))));
      d.appendChild(s); d.appendChild(el('p', 'note', CATS[cat][1]));
      var all = list.every(function (i) { return selected.has(i.path); });
      d.appendChild(button(all ? 'لغو انتخاب این دسته' : 'انتخاب همه‌ی این دسته', function () {
        list.forEach(function (i) { if (all) selected.delete(i.path); else selected.add(i.path); });
        renderFiles(cat);
      }));
      var shown = 0;
      var more = button('نمایش بیشتر', page);
      function page() {
        list.slice(shown, shown + 50).forEach(function (i) {
          var row = el('label', 'item'), c = el('input'), t = el('div', 'info');
          c.type = 'checkbox'; c.checked = selected.has(i.path);
          c.onchange = function () { if (c.checked) selected.add(i.path); else selected.delete(i.path); updateBar(); };
          t.appendChild(el('b', '', cat === 'cache' ? i.path.split('/').slice(-2)[0] : i.name));
          t.appendChild(el('small', '', i.path.replace(/^\/storage\/emulated\/0\//, '')));
          row.appendChild(c); row.appendChild(t); row.appendChild(el('span', 'size', fmt(i.bytes)));
          d.insertBefore(row, more);
        });
        shown += 50; more.hidden = shown >= list.length;
      }
      d.appendChild(more); page(); box.appendChild(d);
    });
    if (!box.firstChild) box.appendChild(el('div', 'empty', scanned ? 'فایل اضافه‌ای پیدا نشد.' : 'اول از صفحه‌ی خانه اسکن کنید.'));
    updateBar();
  }

  function confirmBox(text, onYes) {
    $('modalText').textContent = text; $('modal').hidden = false;
    $('yes').onclick = function () { $('modal').hidden = true; onYes(); };
    $('no').onclick = function () { $('modal').hidden = true; };
  }
  function clean() {
    var chosen = items.filter(function (i) { return selected.has(i.path); });
    var personal = chosen.filter(function (i) { return !CATS[i.cat][2] && i.cat !== 'empty'; }).length;
    var text = num(chosen.length) + ' مورد (' + fmt(sum(chosen)) + ') برای همیشه حذف شود؟';
    if (personal) text += ' ' + num(personal) + ' مورد از آن‌ها ممکن است فایل شخصی باشد.';
    confirmBox(text, function () {
      busy('در حال پاک‌سازی…', function () {
        return call('deleteItems', { paths: chosen.map(function (i) { return i.path; }) }).then(function (r) {
          var gone = new Set(r.removed);
          items = items.filter(function (i) { return !gone.has(i.path); });
          selected = new Set(); renderFiles();
          toast(fmt(r.freed) + ' آزاد شد' + (r.fail ? '؛ ' + num(r.fail) + ' مورد حذف نشد' : ''));
          return refresh();
        });
      });
    });
  }

  function loadApps() {
    busy('در حال خواندن برنامه‌ها…', function () {
      return call('listApps').then(function (r) {
        apps = r.apps.sort(function (a, b) { return b.bytes - a.bytes; });
        renderApps(); renderHealth();
      });
    });
  }
  function appCard(a, extra, cls) {
    var c = el('div', 'card'), line = el('div', 'line'), t = el('div', 'info'), two = el('div', 'two');
    t.appendChild(el('b', '', a.label));
    t.appendChild(el('small', cls, extra));
    line.appendChild(t); line.appendChild(el('span', 'size', fmt(a.bytes)));
    two.appendChild(button('کش و تنظیمات', function () { screen('app', a.pkg); }));
    two.appendChild(button('حذف برنامه', function () { screen('uninstall', a.pkg); }));
    c.appendChild(line); c.appendChild(two); return c;
  }
  function renderApps() {
    var box = $('appList'); box.textContent = '';
    apps.forEach(function (a) { box.appendChild(appCard(a, a.cache >= 0 ? 'کش: ' + fmt(a.cache) : 'حجم کش نامشخص')); });
    if (!apps.length) box.appendChild(el('div', 'empty', 'برنامه‌ای پیدا نشد.'));
  }

  function renderHealth() {
    if (!info) return;
    var box = $('issues'); box.textContent = '';
    function issue(text, label, fn) {
      var c = el('div', 'card'); c.appendChild(el('p', '', text));
      if (label) c.appendChild(button(label, fn));
      box.appendChild(c);
    }
    if (info.free < info.total * 0.15) issue('حافظه تقریباً پر است. این می‌تواند گوشی را کند کند.', 'اسکن حافظه', scan);
    if (info.lowRam || info.ramFree < info.ramTotal * 0.15) issue('رم آزاد کم است.', 'بستن برنامه‌های پس‌زمینه', boost);
    if (info.batteryTemp >= 42) issue('باتری داغ است (' + num(info.batteryTemp) + ' درجه). گوشی را از شارژ و آفتاب دور کنید.');
    if (info.sdk < 29) issue('نسخه‌ی اندروید شما (' + info.android + ') قدیمی است. اگر به‌روزرسانی دارید نصب کنید.');
    if (info.adb) issue('اشکال‌زدایی USB روشن است. اگر لازم ندارید خاموشش کنید.', 'تنظیمات توسعه‌دهنده', function () { screen('developer'); });
    if (!box.firstChild) issue('در بررسی حافظه، رم، باتری و تنظیمات مشکلی دیده نشد.');
    if (!apps) { box.appendChild(button('بررسی برنامه‌های نصب‌شده', loadApps)); return; }
    var risky = apps.filter(function (a) { return a.unknownSource && a.risks.length; });
    box.appendChild(el('p', 'note', 'برنامه‌های نصب‌شده از منبع نامشخص با دسترسی حساس: ' + num(risky.length) + '. این آنتی‌ویروس نیست و به معنی مخرب بودن آن‌ها نیست.'));
    risky.forEach(function (a) { box.appendChild(appCard(a, a.risks.join('، '), 'risk')); });
  }

  function boost() {
    busy('در حال بستن برنامه‌های پس‌زمینه…', function () {
      return call('boostRam').then(function (r) {
        toast(r.freed > 0 ? 'حدود ' + fmt(r.freed) + ' رم آزاد شد' : 'رم قابل‌توجهی آزاد نشد');
        return refresh();
      });
    });
  }

  function show(name) {
    tab = name;
    ['home', 'files', 'apps', 'health'].forEach(function (n) { $(n).hidden = n !== name; });
    Array.prototype.forEach.call(document.querySelectorAll('nav button'), function (b) { b.className = b.dataset.tab === name ? 'on' : ''; });
    window.scrollTo(0, 0); updateBar();
    if (name === 'apps' && !apps && plugin) loadApps();
  }

  document.addEventListener('click', function (e) {
    var b = e.target.closest('button'); if (!b) return;
    if (b.dataset.tab) show(b.dataset.tab);
    var a = b.dataset.act;
    if (a === 'perm') call('requestAccess').then(refresh).catch(fail);
    if (a === 'scan') scan();
    if (a === 'boost') boost();
    if (a === 'clean') clean();
    if (a === 'screen') screen(b.dataset.type);
  });
  // Re-check after coming back from a system settings screen.
  document.addEventListener('visibilitychange', function () {
    if (document.hidden || !plugin) return;
    var had = info && info.usageAccess;
    refresh().then(function () { if (apps && (tab === 'apps' || had !== info.usageAccess) && !working) loadApps(); }).catch(fail);
  });

  if (plugin) refresh().catch(fail);
  else $('sub').textContent = 'پیش‌نمایش؛ عملکرد واقعی فقط روی گوشی';
})();
