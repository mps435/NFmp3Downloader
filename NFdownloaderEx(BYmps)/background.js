function getYoutubeCookies() {
    return new Promise((resolve) => {
        chrome.cookies.getAll({ url: 'https://www.youtube.com' }, (cookies) => {
            if (!cookies || cookies.length === 0) { resolve(null); return; }
            let fileContent = "# Netscape HTTP Cookie File\n";
            cookies.forEach(c => {
                let domain = c.domain; let incSub = domain.startsWith('.') ? "TRUE" : "FALSE";
                let secure = c.secure ? "TRUE" : "FALSE"; let exp = c.expirationDate ? Math.round(c.expirationDate) : 0;
                fileContent += `${domain}\t${incSub}\t${c.path}\t${secure}\t${exp}\t${c.name}\t${c.value}\n`;
            });
            resolve(fileContent);
        });
    });
}
function checkFileExists(url) {
    if (!url) return Promise.resolve(false);
    return fetch(url, { method: 'GET' })
        .then(res => res.ok)
        .catch(() => false);
}
async function checkAndOpen(primaryUrl, defaultUrl, onComplete, onSuccessTabLoad) {
    let targetUrl = null;
    const primaryExists = await checkFileExists(primaryUrl);
    if (primaryExists) {
        targetUrl = primaryUrl;
    } else {

        const defaultExists = await checkFileExists(defaultUrl);
        if (defaultExists) {
            targetUrl = defaultUrl;
        }
    }

    if (targetUrl) {
        chrome.tabs.create({ url: targetUrl }, (newTab) => {
            chrome.tabs.onUpdated.addListener(function listener(tabId, info) {
                if (tabId === newTab.id && info.status === 'complete') {
                    chrome.tabs.onUpdated.removeListener(listener);
                    if (onSuccessTabLoad) onSuccessTabLoad(tabId);
                }
            });
        });
        if (onComplete) onComplete(true);
    } else {
        if (onComplete) onComplete(false);
    }
}

chrome.action.onClicked.addListener((tab) => {
    chrome.tabs.query({ url: "file:///*/*index.html*" }, (tabs) => {
        let appTab = tabs.find(t => t.url.includes('NFmp3Downloader'));
        chrome.storage.local.get(['userConfig', 'nfAppUrl'], (result) => {
            const config = result.userConfig || { btnStyle: 'classic' };
            if (appTab) {
                chrome.tabs.update(appTab.id, { active: true });
                chrome.windows.update(appTab.windowId, { focused: true });
                chrome.tabs.sendMessage(appTab.id, { action: 'trigger_ext_settings', config });
            } else {
                const defaultUrl = 'file:///C:/Program%20Files/NFmp3Downloader/app/web/index.html';
                checkAndOpen(result.nfAppUrl, defaultUrl, (success) => {
                    if (!success) {

                        chrome.tabs.create({ url: defaultUrl });
                    }
                }, (tabId) => {
                    chrome.tabs.sendMessage(tabId, { action: 'trigger_ext_settings', config });
                });
            }
        });
    });
});

chrome.runtime.onMessage.addListener((request, sender, sendResponse) => {
    if (request.action === 'request_ext_settings') {
        chrome.storage.local.get(['userConfig'], (result) => {
            sendResponse({ config: result.userConfig || { btnStyle: 'classic' } });
        });
        return true;
    }
    if (request.action === 'get_cookies') {
        getYoutubeCookies().then(cookies => sendResponse({ cookies }));
        return true;
    }

    if (request.action === 'get_latest_media') {
        sendResponse({ mediaUrl: tabMediaUrls[sender.tab.id] || null });
        return true;
    }
    if (request.action === 'set_ext_config') {
        chrome.storage.local.get(['userConfig'], (res) => {
            let uConf = res.userConfig || {}; uConf[request.key] = request.value;
            chrome.storage.local.set({ userConfig: uConf });
        });
    }
    if (request.action === 'open_app') {
        let ytUrl = request.url;
        let directUrl = request.directUrl;
        let title = request.title;
        let thumbnail = request.thumbnail;
        const proceedWithApp = async (finalTitle, finalThumb) => {
            chrome.extension.isAllowedFileSchemeAccess(async (isAllowed) => {
                if (!isAllowed) {
                    chrome.tabs.create({ url: 'chrome://extensions/?id=' + chrome.runtime.id });
                    if (sender && sender.tab) chrome.tabs.sendMessage(sender.tab.id, { action: 'alert_needs_permission' });
                    return;
                }
                const cookies = await getYoutubeCookies();
                chrome.tabs.query({ url: "file:///*/*index.html*" }, (tabs) => {
                    let appTab = tabs.find(t => t.url.includes('NFmp3Downloader'));
                    if (appTab) {
                        chrome.tabs.update(appTab.id, { active: true });
                        chrome.windows.update(appTab.windowId, { focused: true });

                        chrome.tabs.sendMessage(appTab.id, { action: 'inject_url', url: ytUrl, directUrl, title: finalTitle, thumbnail: finalThumb, cookies }, (response) => {
                            if (chrome.runtime.lastError) {
                                const errMsg = chrome.runtime.lastError.message || "";

                                if (errMsg.includes("Could not establish connection") || errMsg.includes("Receiving end does not exist")) {
                                    chrome.tabs.onUpdated.addListener(function listener(tabId, info) {
                                        if (tabId === appTab.id && info.status === 'complete') {
                                            chrome.tabs.onUpdated.removeListener(listener);
                                            chrome.tabs.sendMessage(tabId, { action: 'inject_url', url: ytUrl, directUrl, title: finalTitle, thumbnail: finalThumb, cookies });
                                        }
                                    });
                                    chrome.tabs.reload(appTab.id);
                                }
                            }
                        });
                    } else {
                        chrome.storage.local.get(['nfAppUrl'], (result) => {
                            const defaultUrl = 'file:///C:/Program%20Files/NFmp3Downloader/app/web/index.html';
                            checkAndOpen(result.nfAppUrl, defaultUrl, (success) => {
                                if (!success && sender && sender.tab) {
                                    chrome.tabs.sendMessage(sender.tab.id, { action: 'alert_no_path' });
                                }
                            }, (tabId) => {
                                chrome.tabs.sendMessage(tabId, { action: 'inject_url', url: ytUrl, directUrl, title: finalTitle, thumbnail: finalThumb, cookies });
                            });
                        });
                    }
                });
            });
        };
        if (sender && sender.tab) {
            chrome.tabs.sendMessage(sender.tab.id, { action: 'get_top_metadata' }, { frameId: 0 }, (topData) => {
                let _ = chrome.runtime.lastError;

                if (topData) {
                    if (!title || sender.frameId !== 0) title = topData.title;
                    if (!thumbnail || sender.frameId !== 0) thumbnail = topData.thumbnail;
                }
                proceedWithApp(title, thumbnail);
            });
        } else {
            proceedWithApp(title, thumbnail);
        }

        return true;
    }
});

let tabMediaUrls = {};

const validExtensions = ['.m3u8', '.mpd', '.mp4'];
const chunkExtensions = ['.m4s', '.ts', 'init.mp4', 'seg.mp4'];
const adRegex = /(?:\/|_|-)(ads?|video_ads)(?:\/|_|-|\.)/i;
const adKeywords = ['doubleclick.net', 'googlesyndication.com', 'ima3', 'vpaid'];

chrome.webRequest.onBeforeRequest.addListener(
    (details) => {
        const url = details.url.toLowerCase();
        const isTarget = validExtensions.some(ext => url.includes(ext));

        if (isTarget) {
            const isChunk = chunkExtensions.some(ext => url.includes(ext));
            const isAd = adRegex.test(url) || adKeywords.some(kw => url.includes(kw));

            if (!isChunk && !isAd) {

                chrome.tabs.sendMessage(details.tabId, {
                    action: 'bind_new_media',
                    url: details.url
                }).catch(() => { });
            }
        }
    },
    { urls: ["<all_urls>"] }
);
chrome.tabs.onRemoved.addListener((tabId) => {
    delete tabMediaUrls[tabId];
});