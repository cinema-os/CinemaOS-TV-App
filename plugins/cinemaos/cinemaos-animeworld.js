/**
 * CinemaOS - AnimeWorld (watchanimeworld.ro) anime (Nuvio QuickJS plugin). Hindi, Tamil, Telugu and English dubs.
 *  id (kitsu:/anilist:/mal:/TMDB via arm.haglund.dev) -> AniList titles -> site search -> series page (episodes are
 *  labelled "season x episode") -> episode page -> player.nekomux.com -> multi-audio HLS.
 * Series only in practice: films sit on the site's other player, whose server answers "No playable source" (2027-01-02).
 * The player says its links last about 20 minutes, but asking again gives the same address. Host notes: no timers.
 */
var CryptoJS = require('crypto-js');
var ARM = 'https://arm.haglund.dev/api/v2';
var UA = 'Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36';

async function getJson(url, headers) {
  var res = await fetch(url, { headers: headers || { Accept: 'application/json' } });
  if (!res.ok) throw new Error('HTTP ' + res.status + ' ' + url);
  return await res.json();
}

/** -> [{ anilist, episode }] candidates, best first. Empty when the id cannot be mapped. */
async function resolveTargets(tmdbId, mediaType, season, episode) {
  var id = String(tmdbId || '').trim();
  var ep = Number(episode) || 1;
  var m = id.match(/^(kitsu|anilist|mal|myanimelist):(\d+)/i);
  if (m) {
    var src = m[1].toLowerCase() === 'mal' ? 'myanimelist' : m[1].toLowerCase();
    if (src === 'anilist') return [{ anilist: Number(m[2]), episode: ep }];
    var r = await getJson(ARM + '/ids?source=' + src + '&id=' + m[2]);
    return r && r.anilist ? [{ anilist: r.anilist, episode: ep }] : [];
  }
  if (!/^\d+$/.test(id)) return [];
  var list;
  // arm's CDN keeps a wrong error page for some ids for two weeks; a changed address gets a fresh answer.
  try { list = await getJson(ARM + '/themoviedb?id=' + id).catch(function () { return getJson(ARM + '/themoviedb?id=' + id + '&retry=1'); }); } catch (e) { return []; }
  if (!Array.isArray(list)) return [];
  list = list.filter(function (e) { return e && e.anilist; }).sort(function (a, b) { return a.anilist - b.anilist; });
  if (mediaType === 'movie') {
    return list.filter(function (e) { return e.media === 'MOVIE'; }).map(function (e) { return { anilist: e.anilist, episode: 1 }; });
  }
  var s = Number(season) || 1;
  var tv = list.filter(function (e) { return e.media === 'TV' || e.media === 'ONA'; });
  var hits = tv.filter(function (e) { return e['themoviedb-season'] === s || (e['themoviedb-season'] == null && s === 1); });
  // ARM often files every cour of a show under TMDB season 1 (The Apothecary Diaries). With no entry for this
  // season, the s-th TV entry (oldest first) stands for it.
  if (!hits.length && s > 1 && tv.length >= s) hits = [tv[s - 1]];
  return hits.map(function (e) { return { anilist: e.anilist, episode: ep }; });
}
var SITE = 'https://watchanimeworld.ro';
var PLAYER = 'https://player.nekomux.com';
var HEADERS = { 'User-Agent': UA, Accept: 'text/html,application/xhtml+xml,*/*;q=0.8', Referer: SITE + '/' };
var PLAY_HEADERS = { 'User-Agent': UA, Referer: PLAYER + '/' };

/** The site's own short names that no AniList title matches. */
var SITE_NAMES = { 101922: 'Demon Slayer' };

async function getText(url) {
  var res = await fetch(url, { headers: HEADERS });
  return res.ok ? await res.text() : '';
}
function decodeEntities(s) {
  return String(s).replace(/&#0?39;|&#8217;|&#8216;|&rsquo;/g, "'").replace(/&amp;|&#0?38;/g, '&').replace(/&quot;/g, '"').replace(/&#82(11|12);/g, '-');
}
/** Title without its season / part words, letters and digits only. */
function norm(s) {
  return String(s || '').toLowerCase().replace(/&/g, 'and').replace(/['\u2019]/g, '')
    .replace(/\b(the\s+)?final season\b|\b(season|part|cour)\s*\d+\b|\b\d+(st|nd|rd|th)\s+season\b/g, '').replace(/[^a-z0-9]+/g, '');
}
function seasonOf(t) {
  var m = String(t).match(/season\s*(\d+)|(\d+)(?:st|nd|rd|th)\s+season/i);
  if (m) return Number(m[1] || m[2]);
  var roman = String(t).match(/\s(II|III|IV|V)$/);
  return roman ? ['', 'I', 'II', 'III', 'IV', 'V'].indexOf(roman[1]) : 1;
}

/**
 * What to look for: { titleId, season, episode, exact }. TMDB numbering is the site's own, so a TMDB id searches by
 * the show's first entry and keeps its season; an anime id carries the season in its title ("... Season 2").
 */
async function lookup(tmdbId, mediaType, season, episode) {
  var id = String(tmdbId || '').trim();
  if (mediaType !== 'movie' && /^\d+$/.test(id)) {
    var first = await resolveTargets(id, mediaType, 1, 1);
    return first.length ? [{ titleId: first[0].anilist, season: Number(season) || 1, episode: Number(episode) || 1, exact: true }] : [];
  }
  return (await resolveTargets(id, mediaType, season, episode)).map(function (t) { return { titleId: t.anilist, season: 0, episode: t.episode, exact: false }; });
}

async function mediaFor(anilist) {
  var res = await fetch('https://graphql.anilist.co', {
    method: 'POST',
    headers: { 'Content-Type': 'application/json', Accept: 'application/json' },
    body: JSON.stringify({ query: 'query($id:Int){Media(id:$id,type:ANIME){format title{english romaji}synonyms}}', variables: { id: anilist } })
  });
  var j = res.ok ? await res.json() : null;
  return (j && j.data && j.data.Media) || null;
}

/** Search hits whose title is exactly one of [names]; no near matches, which would play a different show. */
async function findPage(names) {
  var wanted = names.map(norm).filter(Boolean);
  // The site finds nothing for "Naruto: Shippuden", so the part before the colon is searched first.
  var queries = [];
  names.slice(0, 2).forEach(function (n) { [n.split(':')[0], n].forEach(function (q) { if (queries.indexOf(q) === -1) queries.push(q); }); });
  for (var i = 0; i < queries.length; i++) {
    var q = queries[i].replace(/\s*(season\s*\d+|\d+(st|nd|rd|th)\s+season|part\s*\d+|the final season)\s*/ig, ' ').trim();
    var html = await getText(SITE + '/?s=' + encodeURIComponent(q));
    var re = /<a href="(https?:\/\/[^"]+)"[^>]*title="([^"]*)"[^>]*class="tip"/g, m;
    while ((m = re.exec(html))) if (wanted.indexOf(norm(decodeEntities(m[2]))) !== -1) return m[1];
  }
  return null;
}

/** -> [{ season, episode, url }]; a film's only entry has no season. */
function parseEpisodes(html) {
  var out = [], re = /<a href="([^"]+)"[^>]*>\s*<div class="epl-num">\s*(?:(\d+)x)?(\d+)/g, m;
  while ((m = re.exec(html))) out.push({ season: m[2] ? Number(m[2]) : 0, episode: Number(m[3]), url: m[1] });
  return out;
}

/** Long shows (Naruto Shippuden, One Piece) keep counting across seasons; others restart at 1 each season. */
function pickEpisode(eps, season, episode, exact) {
  function at(s, e) { return eps.find(function (x) { return x.season === s && x.episode === e; }); }
  var own = eps.filter(function (x) { return x.season === season; });
  var start = own.length ? Math.min.apply(null, own.map(function (x) { return x.episode; })) : 1;
  if (at(season, episode)) return at(season, episode);
  if (exact && own.length && start > 1 && episode < start) return at(season, start + episode - 1);
  var counting = eps.some(function (x) { return x.season > 1; }) && !eps.some(function (x) { return x.season > 1 && x.episode === 1; });
  // An anime id numbers the whole run from 1, whatever season the site files it under.
  if (!exact && season === 1 && counting) return eps.find(function (x) { return x.episode === episode; });
  return null;
}

/** Player links in an episode page: each server option holds a base64 iframe. */
function playerIds(html) {
  var out = [], re = /<option[^>]*value="([A-Za-z0-9+\/=]{16,})"/g, m;
  while ((m = re.exec(html))) {
    var frame = '';
    try { frame = CryptoJS.enc.Base64.parse(m[1]).toString(CryptoJS.enc.Utf8); } catch (e) {}
    var id = (frame.match(/player\.nekomux\.com\/episode\/(\d+)/) || [])[1];
    if (id && out.indexOf(id) === -1) out.push(id);
  }
  return out;
}

async function streamFor(playerId) {
  var j = await getJson(PLAYER + '/episode/' + playerId + '/source', { 'User-Agent': UA, Accept: 'application/json', Referer: PLAYER + '/episode/' + playerId });
  if (!j || !j.ok || !/^https?:/.test(String(j.url))) return null;
  var master = '';
  try { var res = await fetch(j.url, { headers: PLAY_HEADERS }); if (!res.ok) return null; master = await res.text(); } catch (e) { return null; }
  var audio = [], re = /#EXT-X-MEDIA:[^\n]*TYPE=AUDIO[^\n]*NAME="([^"]+)"/g, m, height = 0;
  while ((m = re.exec(master))) if (audio.indexOf(m[1]) === -1) audio.push(m[1]);
  (master.match(/RESOLUTION=\d+x\d+/g) || []).forEach(function (r) { height = Math.max(height, Number(r.split('x')[1])); });
  return { url: j.url, audio: audio, quality: height ? height + 'p' : 'Auto' };
}

async function getStreams(tmdbId, mediaType, season, episode) {
  try {
    var wants = await lookup(tmdbId, mediaType, season, episode);
    for (var i = 0; i < wants.length; i++) {
      var w = wants[i], media = await mediaFor(w.titleId);
      if (!media) continue;
      var t = media.title || {}, names = [t.english, t.romaji].filter(Boolean);
      var film = media.format === 'MOVIE';
      // "Season 3 Part 2" starts at 1 here but mid-season on the site: no answer beats the wrong episode.
      if (!w.exact && !film && names.some(function (n) { return /\b(part|cour)\s*[2-9]\b|final season/i.test(n); })) continue;
      var page = await findPage(names.concat(SITE_NAMES[w.titleId] || [], (media.synonyms || []).filter(function (s) { return /^[\x20-\x7e]{6,}$/.test(s); })));
      if (!page) continue;
      var eps = parseEpisodes(await getText(page));
      var ep = film ? eps.find(function (x) { return !x.season; }) : pickEpisode(eps, w.season || Math.max.apply(null, names.map(seasonOf)), w.episode, w.exact);
      if (!ep) continue;
      var ids = playerIds(await getText(ep.url)), out = [];
      for (var k = 0; k < ids.length && k < 2; k++) {
        var s = null;
        try { s = await streamFor(ids[k]); } catch (e) {}
        if (!s) continue;
        var tag = s.audio.length > 1 ? 'Multi-audio' : s.audio[0] || 'Dub';
        out.push({
          name: 'AnimeWorld \u00b7 ' + tag + ' \u00b7 ' + s.quality,
          title: 'AnimeWorld \u00b7 ' + (s.audio.join(', ') || 'HLS'),
          url: s.url,
          quality: s.quality,
          language: s.audio.join(', ') || 'Hindi',
          provider: 'AnimeWorld',
          type: 'hls',
          headers: PLAY_HEADERS
        });
      }
      if (out.length) return out;
    }
    return [];
  } catch (e) {
    console.log('[cinemaos-animeworld] ' + (e && e.message ? e.message : e));
    return [];
  }
}

module.exports = { getStreams: getStreams };
