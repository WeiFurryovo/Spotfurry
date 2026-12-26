"""Fail CI if the daily debug build contains a retired playback engine or loses a core screen."""
from pathlib import Path
import sys
import zipfile

PACKAGE = b'Lcom/weifurry/spotfurry/'
REMOVED = [b'spotifywidevine/', b'spotifysoloist/', b'spotifynative/']
REQUIRED = [b'audio/LocalAudioService;', b'playback/SourceReadinessKt;', b'data/spotify/SpotifySession;',
            b'presentation/routes/SpotifyLibraryRouteKt;', b'presentation/routes/LocalDocumentRouteKt;',
            b'presentation/routes/SpotifyAccountRouteKt;', b'diagnostics/WatchDrmProbe;',
            b'diagnostics/WidevineProvisioner;', b'diagnostics/ProvisionTransport;',
            b'diagnostics/AndroidWidevine;', b'diagnostics/SystemProvisionRequest;',
            b'presentation/routes/SpotifyWidevineRouteKt;', b'widevine/WidevineMediaSource;',
            b'widevine/WidevineLicense;', b'widevine/WidevineStartGate;', b'widevine/ConfirmedLicenseCallback;',
            b'watch/SpotifyWatchService;', b'watch/WatchBrowser;', b'watch/WatchConnection;',
            b'presentation/routes/SpotifyWatchRouteKt;']


def check(path):
    needed = set(REQUIRED)
    with zipfile.ZipFile(path) as apk:
        assets = {'assets/watch-player.html', 'assets/watch-bridge/bridge.js',
                  'assets/watch-bridge/manifest.json', 'assets/omni.ja'}
        if not assets.issubset(apk.namelist()):
            raise ValueError('Missing embedded watch player assets')
        abis = {entry.split('/')[1] for entry in apk.namelist() if entry.startswith('lib/') and entry.endswith('.so')}
        if not abis or any(f'lib/{abi}/libxul.so' not in apk.namelist() for abi in abis):
            raise ValueError('Incomplete watch browser ABI')
        if apk.testzip() is not None:
            raise ValueError('APK integrity check failed')
        for entry in apk.namelist():
            if entry.endswith('libspotfurry_librespot.so'):
                raise ValueError('Found retired playback binary')
            if entry.endswith('.dex'):
                dex = apk.read(entry)
                for prefix in REMOVED:
                    if PACKAGE + prefix in dex:
                        raise ValueError('Found retired engine ' + prefix.decode())
                if any(marker in dex for marker in (b'WidevineLanPairingServer;', b'WidevineCredentialStore;',
                                                     b'SpotifyWebSessionClient;', b'SpotifyWidevineAudioService;')):
                    raise ValueError('Found a legacy credential or service class')
                needed = {name for name in needed if PACKAGE + name not in dex}
        if needed:
            raise ValueError('Missing daily components: ' + str(sorted(needed)))
    print('Verified daily APK components and excluded experiment engines')


if __name__ == '__main__':
    check(Path(sys.argv[1]))
