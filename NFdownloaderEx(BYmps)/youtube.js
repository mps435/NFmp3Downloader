const EXT_VERSION = 0.3;
const userLang = navigator.language.startsWith('he') ? 'he' : 'en';
const i18n = {
    en: {
        btnText: "Download",
        btnVideoText: "Download Video",
        btnClipText: "Download Video",
    },
    he: {
        btnText: "הורד",
        btnVideoText: "הורד וידאו",
        btnClipText: "הורד סרטון",
    }
}[userLang];

let lastActiveVideo = null;
document.addEventListener('play', (e) => { if (e.target.tagName === 'VIDEO') lastActiveVideo = e.target; }, true);
document.addEventListener('loadstart', (e) => { if (e.target.tagName === 'VIDEO') lastActiveVideo = e.target; }, true);
chrome.runtime.onMessage.addListener((request, sender, sendResponse) => {
    if (request.action === 'bind_new_media' && lastActiveVideo) {
        lastActiveVideo.dataset.sniffedUrl = request.url;
    }

    if (request.action === 'get_top_metadata') {
        const ignoreTitleDomains = [
            'whatsapp.com', 'telegram.org', 'messenger.com',
            'facebook.com', 'instagram.com', 'twitter.com', 'x.com', 'ysiva.thechats.click', 'chatfree.app', 'black-cat.thechats.click', 'authenti.newsupdates.click', 'hagizra.news', 'tiktok.com'
        ];
        const isFeedSite = ignoreTitleDomains.some(domain => window.location.hostname.includes(domain));

        let topTitle = document.title;
        if (topTitle && topTitle.endsWith(" - YouTube")) {
            topTitle = topTitle.replace(" - YouTube", "").trim();
        }
        topTitle = topTitle.replace(/^\(\d+\)\s*/, "");
        if (isFeedSite) topTitle = null;

        let topThumb = null;
        const ogImage = document.querySelector('meta[property="og:image"]');
        if (ogImage && ogImage.content) topThumb = ogImage.content;

        sendResponse({ title: topTitle, thumbnail: topThumb });
    }
});
let currentConfig = {
    selectors: [
        'ytd-watch-metadata ytd-menu-renderer #top-level-buttons-computed',
        'ytd-watch-metadata ytd-menu-renderer #flexible-item-buttons',
        'ytd-playlist-header-renderer ytd-menu-renderer #top-level-buttons-computed'
    ]
};

let userConfig = { btnStyle: 'classic', enableGenericFloatingBtn: false };

chrome.storage.local.get(['userConfig'], (result) => {
    if (result.userConfig) {
        userConfig = { ...userConfig, ...result.userConfig };
    }
});

function getTargetUrlAndMetadata(isNetube, btn) {
    if (isNetube) {
        let url = window.location.href;
        const ytBtn = Array.from(document.querySelectorAll('a, button')).find(el => el.textContent && el.textContent.includes('פתח ב-YouTube'));
        if (ytBtn && ytBtn.tagName === 'A' && ytBtn.href.includes('youtube.com')) {
            url = ytBtn.href;
        } else {
            const iframe = document.querySelector('iframe[src*="youtube.com/embed/"]');
            if (iframe) url = `https://www.youtube.com/watch?v=${iframe.src.split('embed/')[1].split('?')[0]}`;
        }
        return { url: url, directUrl: null, title: document.title };
    }

    const isYouTube = window.location.hostname.includes('youtube.com') || window.location.hostname.includes('youtube-nocookie.com');
    if (isYouTube) {
        let url = window.location.href;
        if (url.includes('/embed/')) {
            url = `https://www.youtube.com/watch?v=${url.split('/embed/')[1].split('?')[0]}`;
        }
        let titleToUse = document.title;
        if (titleToUse && titleToUse.endsWith(" - YouTube")) {
            titleToUse = titleToUse.replace(" - YouTube", "").trim();
        }
        titleToUse = titleToUse.replace(/^\(\d+\)\s*/, "");
        let thumbnailUrl = null;
        let videoIdMatch = url.match(/[?&]v=([^&]+)/) || url.match(/youtu\.be\/([^?]+)/);
        if (videoIdMatch && videoIdMatch[1]) {
            thumbnailUrl = `https://i.ytimg.com/vi/${videoIdMatch[1]}/hqdefault.jpg`;
        }

        return { url: url, directUrl: null, title: titleToUse, thumbnail: thumbnailUrl };
    }
    let videoEl = btn ? btn.videoRef : document.querySelector('video');
    let directUrl = null;

    if (videoEl) {
        if (videoEl.src && !videoEl.src.startsWith('blob:')) {
            directUrl = videoEl.src;
        } else {
            let sources = videoEl.querySelectorAll('source');
            for (let sourceEl of sources) {
                if (sourceEl && sourceEl.src && !sourceEl.src.startsWith('blob:')) {
                    directUrl = sourceEl.src;
                    if (directUrl.includes('.m3u8') || directUrl.includes('.mp4')) {
                        break;
                    }
                }
            }
        }
        if (!directUrl) {
            for (let attr of ['data-src', 'data-video-url', 'data-video', 'data-url']) {
                let val = videoEl.getAttribute(attr);
                if (val && !val.startsWith('blob:')) {
                    directUrl = val;
                    break;
                }
            }
        }
    }
    const ignoreTitleDomains = [
        'whatsapp.com', 'telegram.org', 'messenger.com',
        'facebook.com', 'instagram.com', 'twitter.com', 'x.com', 'thechats.click', 'chatfree.app', 'authenti.newsupdates.click', 'hagizra.news', 'tiktok.com'
    ];

    const currentHost = window.location.hostname;
    const isFeedSite = ignoreTitleDomains.some(domain => currentHost.includes(domain));

    let titleToUse = document.title;
    if (isFeedSite) {
        titleToUse = null;
    }
    let thumbnailUrl = null;
    const ogImage = document.querySelector('meta[property="og:image"]');
    if (ogImage && ogImage.content) {
        thumbnailUrl = ogImage.content;
    } else if (videoEl && videoEl.poster) {
        thumbnailUrl = videoEl.poster;
    }

    return { url: window.location.href, directUrl: directUrl, title: titleToUse, thumbnail: thumbnailUrl };
} function tryInjectButton() {
    const currentHost = window.location.hostname;

    const isYouTube = window.location.hostname.includes('youtube.com') || window.location.hostname.includes('youtube-nocookie.com'); const isYouTubeEmbed = isYouTube && window.location.pathname.includes('/embed/');
    const isNetube = window.location.hostname.includes('netube.co.il');

    const unsupportedDomains = [
        'chat.google.com',
        'mail.google.com',
        'web.whatsapp.com',
        'web.telegram.org'
    ];
    if (unsupportedDomains.some(domain => currentHost.includes(domain))) {
        return;
    }

    const isEmbeddedInNetube = document.referrer.includes('netube.co.il') ||
        (window.location.ancestorOrigins && Array.from(window.location.ancestorOrigins).some(o => o.includes('netube.co.il')));

    if (isYouTubeEmbed) return;

    let isGenericSite = false;
    let actionBar = null;
    let videoEl = null;
    const effectiveYtBtnStyle = isYouTubeEmbed ? 'floating' : userConfig.btnStyle;

    if (isNetube) {
        actionBar = document.querySelector('.video-page-actions');
    } else if (isYouTube) {
        if (effectiveYtBtnStyle === 'floating') {
            actionBar = document.querySelector('#movie_player') || document.querySelector('.html5-video-player');
        } else {
            for (let selector of currentConfig.selectors) {
                let el = document.querySelector(selector);
                if (el && el.offsetParent !== null) { actionBar = el; break; }
            }
        }
    } else {
        isGenericSite = true;
        let injectedAny = false;
        const ytIframes = document.querySelectorAll('iframe[src*="youtube.com/embed/"], iframe[src*="youtube-nocookie.com/embed/"]');
        ytIframes.forEach(iframe => {
            if (iframe.parentElement && !iframe.parentElement.querySelector('.nf-iframe-btn-container')) {
                injectIframeButton(iframe);
                injectedAny = true;
            }
        });
        if (userConfig.enableGenericFloatingBtn) {
            const videos = document.querySelectorAll('video');
            videos.forEach(vid => {
                if ((vid.offsetWidth > 0 || vid.offsetHeight > 0 || vid.readyState > 0) && !vid.parentElement.querySelector('.nf-generic-btn')) {
                    injectSingleGenericButton(vid);
                    injectedAny = true;
                }
            });
        }

        if (!injectedAny) return;
        return;
    }

    if (!actionBar || document.querySelector('#nf-download-btn')) return;

    const btn = document.createElement('button');
    btn.id = 'nf-download-btn';
    btn.videoRef = videoEl;

    const classicSvg = `<svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" style="flex-shrink: 0; margin-inline-start: 4px;"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"></path><polyline points="7 10 12 15 17 10"></polyline><line x1="12" y1="15" x2="12" y2="3"></line></svg>`;

    if (isNetube) {

        const netubeSvg = `<svg viewBox="0 0 24 24" width="15" height="15" fill="none" stroke="currentColor" stroke-width="2" stroke-linecap="round" stroke-linejoin="round" style="flex-shrink: 0;"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"></path><polyline points="7 10 12 15 17 10"></polyline><line x1="12" y1="15" x2="12" y2="3"></line></svg>`;
        btn.innerHTML = `${netubeSvg}<span style="white-space: nowrap; font-weight: 500;">${i18n.btnText}</span>`;

        btn.style.cssText = `background-color: var(--bg-card, #1E293B); color: var(--text, #F1F5F9); border: 1px solid var(--border, #334155); padding: 0 16px; height: 40px; border-radius: 9px; cursor: pointer; font-family: Roboto, Rubik, Arial, sans-serif; font-size: 14px; display: inline-flex; align-items: center; justify-content: center; gap: 8px; margin: 0; transition: all 0.2s ease; box-sizing: border-box;`;

        btn.onmouseover = () => btn.style.backgroundColor = "var(--bg-hover, #334155)";
        btn.onmouseout = () => btn.style.backgroundColor = "var(--bg-card, #1E293B)";

    } else if (isYouTube && effectiveYtBtnStyle === 'official') {

        const officialIcon = `<svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" style="flex-shrink: 0;"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"></path><polyline points="7 10 12 15 17 10"></polyline><line x1="12" y1="15" x2="12" y2="3"></line></svg>`;
        btn.innerHTML = `${officialIcon}<span style="font-size: 14px; font-weight: 500; line-height: 1;">${i18n.btnText}</span>`;
        btn.style.cssText = `background-color: var(--yt-spec-button-chip-background-hover, rgba(0, 0, 0, 0.05)); color: var(--yt-spec-text-primary, #0f0f0f); border: none; border-radius: 20px; padding: 0 16px; height: 40px; font-family: "Roboto", "Arial", sans-serif; font-weight: 500; display: inline-flex; align-items: center; justify-content: center; gap: 8px; cursor: pointer; margin-inline-start: 8px; margin-inline-end: 6px; transition: background-color 0.2s; box-sizing: border-box;`;
        btn.onmouseover = () => btn.style.backgroundColor = 'var(--yt-spec-badge-chip-background, rgba(0, 0, 0, 0.1))';
        btn.onmouseout = () => btn.style.backgroundColor = 'var(--yt-spec-button-chip-background-hover, rgba(0, 0, 0, 0.05))';

    } else if (isYouTube && effectiveYtBtnStyle === 'floating') {
        const dlIconMedium = `<img src="${chrome.runtime.getURL('icon_mini.png')}" style="width: 18px; height: 18px; flex-shrink: 0; object-fit: contain; margin: 0; padding: 0; background: transparent !important;">`;
        btn.innerHTML = `${dlIconMedium}<span class="nf-btn-text" style="font-size: 13px; font-weight: 600; line-height: 1;">${i18n.btnVideoText}</span>`;

        if (isYouTubeEmbed) {

            if (!document.getElementById('nf-embed-style')) {
                const style = document.createElement('style');
                style.id = 'nf-embed-style';
                style.textContent = `
                    .ytp-fullscreen.ytp-autohide #nf-download-btn {
                        opacity: 0 !important;
                        pointer-events: none !important;
                    }
                `;
                document.head.appendChild(style);
            }
            btn.style.cssText = `position: absolute; top: 65px; right: 12px; z-index: 2147483647 !important; background: rgba(44, 62, 80, 0.95); color: #ecf0f1; border: 1px solid #34495e; border-radius: 8px; padding: 6px 12px; font-family: 'Varela Round', system-ui, sans-serif; display: flex; align-items: center; gap: 6px; direction: rtl; cursor: pointer; opacity: 0.85; box-shadow: 0 3px 8px rgba(0,0,0,0.3); transition: opacity 0.3s ease, background 0.2s, transform 0.2s;`;
            btn.onmouseenter = () => { btn.style.background = 'rgba(52, 73, 94, 1)'; btn.style.transform = 'scale(1.03)'; btn.style.opacity = '1'; };
            btn.onmouseleave = () => { btn.style.background = 'rgba(44, 62, 80, 0.95)'; btn.style.transform = 'scale(1)'; btn.style.opacity = '0.85'; };

        } else {

            btn.style.cssText = `position: absolute; top: 12px; right: 12px; z-index: 9999; background: rgba(44, 62, 80, 0.95); color: #ecf0f1; border: 1px solid #34495e; border-radius: 8px; padding: 6px 12px; font-family: 'Varela Round', system-ui, sans-serif; display: flex; align-items: center; gap: 6px; direction: rtl; cursor: pointer; opacity: 0; box-shadow: 0 3px 8px rgba(0,0,0,0.3); transition: opacity 0.2s, background 0.2s, transform 0.2s;`;
            btn.onmouseenter = () => { btn.style.background = 'rgba(52, 73, 94, 1)'; btn.style.transform = 'scale(1.03)'; };
            btn.onmouseleave = () => { btn.style.background = 'rgba(44, 62, 80, 0.95)'; btn.style.transform = 'scale(1)'; };

            actionBar.addEventListener('mouseenter', () => btn.style.opacity = '1');
            actionBar.addEventListener('mouseleave', () => btn.style.opacity = '0');
            if (actionBar.matches(':hover')) btn.style.opacity = '1';
        }

    } else if (isYouTube) {

        btn.innerHTML = `<span style="margin-top: 1px;">${i18n.btnText}</span>${classicSvg}`;
        btn.style.cssText = `background-color: #d85a53; color: white; border: none; padding: 0 16px; height: 40px; border-radius: 18px; cursor: pointer; font-weight: 500; font-family: 'Roboto', Arial, sans-serif; font-size: 14px; display: inline-flex; align-items: center; margin-inline-end: 8px;`;

    } else if (isGenericSite) {
        const dlIconSmall = `<img src="${chrome.runtime.getURL('icon_mini.png')}" style="width: 16px; height: 16px; flex-shrink: 0; object-fit: contain; margin: 0; padding: 0; background: transparent !important; border: none !important; box-shadow: none !important;">`;
        btn.innerHTML = `${dlIconSmall}<span class="nf-btn-text" style="font-size: 12px; font-weight: 600; line-height: 1;">${i18n.btnVideoText}</span>`;
        btn.style.cssText = `position: absolute; top: 8px; right: 8px; z-index: 9999; background: rgba(44, 62, 80, 0.95); color: #ecf0f1; border: 1px solid #34495e; border-radius: 6px; padding: 4px 8px; font-family: 'Varela Round', system-ui, sans-serif; display: flex; align-items: center; gap: 5px; direction: rtl; cursor: pointer; opacity: 0; box-shadow: 0 2px 6px rgba(0,0,0,0.3); transition: opacity 0.2s, background 0.2s, transform 0.2s;`;
        btn.onmouseenter = () => { btn.style.background = 'rgba(52, 73, 94, 1)'; btn.style.transform = 'scale(1.03)'; };
        btn.onmouseleave = () => { btn.style.background = 'rgba(44, 62, 80, 0.95)'; btn.style.transform = 'scale(1)'; };
        const parentStyle = window.getComputedStyle(actionBar);
        if (parentStyle.position === 'static') actionBar.style.position = 'relative';
        actionBar.addEventListener('mouseenter', () => btn.style.opacity = '1');
        actionBar.addEventListener('mouseleave', () => btn.style.opacity = '0');

    } else if (userConfig.btnStyle === 'official') {
        const officialIcon = `<svg viewBox="0 0 24 24" width="20" height="20" fill="none" stroke="currentColor" stroke-width="2.2" stroke-linecap="round" stroke-linejoin="round" style="flex-shrink: 0;"><path d="M21 15v4a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2v-4"></path><polyline points="7 10 12 15 17 10"></polyline><line x1="12" y1="15" x2="12" y2="3"></line></svg>`;
        btn.innerHTML = `${officialIcon}<span style="font-size: 14px; font-weight: 500; line-height: 1;">${i18n.btnText}</span>`;
        btn.style.cssText = `background-color: var(--yt-spec-button-chip-background-hover, rgba(0, 0, 0, 0.05)); color: var(--yt-spec-text-primary, #0f0f0f); border: none; border-radius: 20px; padding: 0 16px; height: 40px; font-family: "Roboto", sans-serif; font-weight: 500; display: inline-flex; align-items: center; justify-content: center; gap: 8px; cursor: pointer; margin-inline-start: 8px; transition: background-color 0.2s;`;
    } else {
        btn.innerHTML = `<span style="margin-top: 1px;">${i18n.btnText}</span>${classicSvg}`;
        btn.style.cssText = `background-color: #d85a53; color: white; border: none; padding: 0 16px; height: 40px; border-radius: 18px; cursor: pointer; font-weight: 500; font-family: 'Roboto', sans-serif; font-size: 14px; display: inline-flex; align-items: center; margin-inline-end: 8px;`;
    }

    btn.onclick = (e) => {

        e.preventDefault(); e.stopPropagation();

        chrome.runtime.sendMessage({ action: 'get_latest_media' }, (res) => {
            const networkUrl = res ? res.mediaUrl : null;
            const data = getTargetUrlAndMetadata(isNetube, btn);
            const isYt = window.location.hostname.includes('youtube.com') || window.location.hostname.includes('youtube-nocookie.com');
            if (networkUrl && !isYt) {
                data.directUrl = networkUrl;
            }

            chrome.runtime.sendMessage({
                action: 'open_app',
                url: data.url,
                directUrl: data.directUrl,
                title: data.title,
                thumbnail: data.thumbnail
            });
        });
    };
    if (isNetube) {
        const channelAvatar = actionBar.querySelector('#video-ch-avatar-main');
        if (channelAvatar) channelAvatar.after(btn); else actionBar.prepend(btn);
    } else if (isGenericSite || effectiveYtBtnStyle === 'floating') {
        actionBar.appendChild(btn);
        const resizeObserver = new ResizeObserver(entries => {
            for (let entry of entries) {
                const textSpan = btn.querySelector('.nf-btn-text');
                if (textSpan) {
                    textSpan.style.display = entry.contentRect.width < 280 ? 'none' : 'inline';
                }
            }
        });
        resizeObserver.observe(actionBar);
    } else {
        actionBar.prepend(btn);
    }
}
function injectIframeButton(iframe) {
    const wrapper = iframe.parentElement;
    if (!wrapper) return;

    const container = document.createElement('div');
    container.className = 'nf-iframe-btn-container';
    container.style.cssText = `position: absolute; top: 8px; right: 8px; z-index: 999999; direction: rtl; pointer-events: auto;`;

    const parentStyle = window.getComputedStyle(wrapper);
    if (parentStyle.position === 'static') wrapper.style.position = 'relative';

    const btn = document.createElement('button');
    const dlIconSmall = `<img src="${chrome.runtime.getURL('icon_mini.png')}" style="width: 16px; height: 16px; flex-shrink: 0; object-fit: contain; margin: 0; padding: 0; background: transparent !important;">`;
    btn.innerHTML = `${dlIconSmall}<span style="font-size: 12px; font-weight: 600; line-height: 1; color: #ecf0f1;">${i18n.btnClipText}</span>`;

    btn.style.cssText = `background: rgba(44, 62, 80, 0.95); color: #ecf0f1; border: 1px solid #34495e; border-radius: 6px; padding: 4px 10px; font-family: 'Varela Round', system-ui, sans-serif; display: flex; align-items: center; gap: 5px; cursor: pointer; opacity: 0.85; box-shadow: 0 2px 5px rgba(0,0,0,0.5); transition: opacity 0.2s, background 0.2s, transform 0.2s; outline: none;`;

    btn.onmouseenter = () => { btn.style.background = 'rgba(52, 73, 94, 1)'; btn.style.transform = 'scale(1.03)'; btn.style.opacity = '1'; };
    btn.onmouseleave = () => { btn.style.background = 'rgba(44, 62, 80, 0.95)'; btn.style.transform = 'scale(1)'; btn.style.opacity = '0.85'; };

    btn.onclick = (e) => {
        e.preventDefault(); e.stopPropagation();
        let url = iframe.src || iframe.getAttribute('data-src');
        if (url && url.includes('/embed/')) {
            url = `https://www.youtube.com/watch?v=${url.split('/embed/')[1].split('?')[0]}`;
        }
        chrome.runtime.sendMessage({
            action: 'open_app',
            url: url,
            directUrl: null,
            title: null
        });
    };

    wrapper.appendChild(container);
    container.appendChild(btn);
}
function injectSingleGenericButton(videoEl) {
    const actionBar = videoEl.parentElement;
    const btn = document.createElement('button');
    btn.className = 'nf-generic-btn';
    btn.videoRef = videoEl;

    const dlIconSmall = `<img src="${chrome.runtime.getURL('icon_mini.png')}" style="width: 16px; height: 16px; flex-shrink: 0; object-fit: contain; margin: 0; padding: 0; background: transparent !important; border: none !important; box-shadow: none !important;">`;
    btn.innerHTML = `${dlIconSmall}<span class="nf-btn-text" style="font-size: 12px; font-weight: 600; line-height: 1;">${i18n.btnVideoText}</span>`;
    btn.style.cssText = `position: absolute; top: 8px; right: 8px; z-index: 9999; background: rgba(44, 62, 80, 0.95); color: #ecf0f1; border: 1px solid #34495e; border-radius: 6px; padding: 4px 8px; font-family: 'Varela Round', system-ui, sans-serif; display: flex; align-items: center; gap: 5px; direction: rtl; cursor: pointer; opacity: 0; box-shadow: 0 2px 6px rgba(0,0,0,0.3); transition: opacity 0.2s, background 0.2s, transform 0.2s;`;

    btn.onmouseenter = () => { btn.style.background = 'rgba(52, 73, 94, 1)'; btn.style.transform = 'scale(1.03)'; };
    btn.onmouseleave = () => { btn.style.background = 'rgba(44, 62, 80, 0.95)'; btn.style.transform = 'scale(1)'; };

    const parentStyle = window.getComputedStyle(actionBar);
    if (parentStyle.position === 'static') actionBar.style.position = 'relative';

    actionBar.addEventListener('mouseenter', () => btn.style.opacity = '1');
    actionBar.addEventListener('mouseleave', () => btn.style.opacity = '0');

    btn.onclick = (e) => {
        e.preventDefault(); e.stopPropagation();

        const data = getTargetUrlAndMetadata(false, btn);
        const isYt = window.location.hostname.includes('youtube.com') || window.location.hostname.includes('youtube-nocookie.com');
        if (!isYt) {
            const specificSniffedUrl = videoEl.dataset.sniffedUrl;
            if (specificSniffedUrl) {
                data.directUrl = specificSniffedUrl;
            }
        }

        chrome.runtime.sendMessage({
            action: 'open_app',
            url: data.url,
            directUrl: data.directUrl,
            title: data.title,
            thumbnail: data.thumbnail

        });
    };

    actionBar.appendChild(btn);
    const resizeObserver = new ResizeObserver(entries => {
        for (let entry of entries) {
            const textSpan = btn.querySelector('.nf-btn-text');
            if (textSpan) {
                textSpan.style.display = entry.contentRect.width < 280 ? 'none' : 'inline';
            }
        }
    });
    resizeObserver.observe(actionBar);
}

document.addEventListener('yt-navigate-finish', () => { setTimeout(tryInjectButton, 300); setTimeout(tryInjectButton, 1000); });
const observer = new MutationObserver(() => { tryInjectButton(); });
if (document.body) { observer.observe(document.body, { childList: true, subtree: true }); }
setInterval(tryInjectButton, 1500);