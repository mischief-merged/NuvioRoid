# Changelog

All notable user-facing changes to NuvioRoid are documented in this file.

The format follows [Keep a Changelog](https://keepachangelog.com/en/1.1.0/). Version numbers use the upstream Nuvio Desktop version plus a fourth fork release number (see [docs/RELEASING.md](docs/RELEASING.md)).

## [Unreleased]

### Fixed

- Downloads held by Keep free space on drive say "Waiting · keeping 100 GB free", the Queue tab explains how many are waiting and links to the setting, and the header shows the amount kept free (#253) ([#254](https://github.com/mischief-merged/NuvioRoid/pull/254)).

## [1.1.45.5] - 2026-12-30

### Added

- Turning on Make room automatically first shows which watched downloads it would move to the Trash, or why nothing can be removed, and the storage summary says when it is blocked (#250) ([#251](https://github.com/mischief-merged/NuvioRoid/pull/251)).
- "Always keep this show" in the Downloads show menus and the show page's download menu protects a whole show from every automatic removal (#246) ([#247](https://github.com/mischief-merged/NuvioRoid/pull/247)).

### Changed

- Download rows show one action each (Pause, Resume, Download now, Play) and short status words: Ready, Downloading, Checking, Queued, Waiting with its reason, Paused, Needs attention, Removing soon (#248) ([#249](https://github.com/mischief-merged/NuvioRoid/pull/249)).
- The season download control on show pages is an icon next to More actions; it names the selected season, shows auto-download, progress and completion, and opens the same menu (#244) ([#245](https://github.com/mischief-merged/NuvioRoid/pull/245)).

### Fixed

- Continue Watching, the show page and episode links no longer offer the episode you just watched when the show's episode list names it twice (#242) ([#243](https://github.com/mischief-merged/NuvioRoid/pull/243)).

## [1.1.45.4] - 2026-12-30

### Added

- An option in Settings, Media, Downloads to empty old downloads from the Trash after 7, 30 or 90 days; only files NuvioRoid put there are deleted, and it is off by default (#237) ([#238](https://github.com/mischief-merged/NuvioRoid/pull/238)).

### Fixed

- Tooltips appear under their control instead of far away, and hovering no longer shifts the items beside it (#239) ([#240](https://github.com/mischief-merged/NuvioRoid/pull/240)).

## [1.1.45.3] - 2026-12-30

### Fixed

- Voice Control and other pointer-based accessibility tools press the control drawn on top instead of a background under it, on the profile picker, the Downloads header and elsewhere (#234) ([#235](https://github.com/mischief-merged/NuvioRoid/pull/235)).
- The next-episode card no longer offers the episode that just played when the show's episode list names an episode twice (#232) ([#233](https://github.com/mischief-merged/NuvioRoid/pull/233)).

## [1.1.45.2] - 2026-12-26

### Fixed

- Undo from Recently deleted, partial download resume and download moves keep working after the Mac restarts (#229) ([#230](https://github.com/mischief-merged/NuvioRoid/pull/230)).

## [1.1.45.1] - 2026-12-26

### Changed

- Brought up to date with upstream 0.1.45-beta: outside players (mpv, VLC, IINA), video-only playback when the audio is locked, the subtitle sync panel, the episode calendar, library lists, torrent downloads, theme-colour focus rings and shelf arrows; the Trakt queue still keeps watches that fail to send (#223) ([#224](https://github.com/mischief-merged/NuvioRoid/pull/224)).

### Fixed

- Accessibility tools such as Voice Control can press controls while a tooltip is showing, and clickable items without a declared role are announced as buttons (#226) ([#227](https://github.com/mischief-merged/NuvioRoid/pull/227)).

## [1.1.42.1] - 2026-12-25

### Added

- The Downloads library shows movies and shows as covers, with a switch back to the list (#216) ([#216](https://github.com/mischief-merged/NuvioRoid/pull/216)).
- A ten-second rewind button, and a caption replay that jumps back a few seconds and shows subtitles just for that stretch before restoring your subtitle setting (#114) ([#188](https://github.com/mischief-merged/NuvioRoid/pull/188)).
- A Mac menu bar with standard commands, Downloads and Profiles in the main navigation, tooltips on icon buttons, and keyboard access to poster options (#78) ([#177](https://github.com/mischief-merged/NuvioRoid/pull/177)).
- A Finish within filter (30, 60 or 120 minutes) on Downloads and Continue watching; items of unknown length are marked, not hidden (#90) ([#176](https://github.com/mischief-merged/NuvioRoid/pull/176)).
- A notification when downloads are held and when a season or collection finishes downloading, with a switch in Settings, Media, Downloads (#86) ([#175](https://github.com/mischief-merged/NuvioRoid/pull/175)).

### Changed

- Downloads screen: auto-download rules as cards with covers, failed downloads in their own group, Play next episode and Go to details in a show's menu, and the Covers or List choice kept between launches (#219) ([#220](https://github.com/mischief-merged/NuvioRoid/pull/220)).
- Downloads screen: one menu per row in place of five to seven buttons, a single style of header controls, sections named Queue and Downloaded, sizes in TB, and clearer menu labels and empty sections (#217) ([#218](https://github.com/mischief-merged/NuvioRoid/pull/218)).
- The Downloads screen is split into sections (Downloading, Library, Auto-download, Recently deleted), with storage on one line and the less used actions in a menu (#215) ([#215](https://github.com/mischief-merged/NuvioRoid/pull/215)).
- Brought up to date with upstream 0.1.42-alpha: built-in Usenet, ClearKey streams, the still-watching prompt, next-episode card dismiss, add-on reordering, and upstream's start-up, window and player fixes (#213) ([#213](https://github.com/mischief-merged/NuvioRoid/pull/213)).
- Player controls no longer redraw with the playhead, and posters and episode cards load at the size they are shown (#124) ([#173](https://github.com/mischief-merged/NuvioRoid/pull/173)).

### Fixed

- After a placeholder clip, the working source starts at the resume point instead of the beginning (#212) ([#212](https://github.com/mischief-merged/NuvioRoid/pull/212)).
- The seek bar no longer jumps back when going fullscreen, changing volume or season, or entering picture-in-picture (#210) ([#210](https://github.com/mischief-merged/NuvioRoid/pull/210)).
- Native memory no longer grows while the app runs: temporary objects made by the player bridge are freed (#208) ([#208](https://github.com/mischief-merged/NuvioRoid/pull/208)).
- Closing a Jellyfin or Emby item before it starts playing no longer clears the resume point saved on the server (#206) ([#206](https://github.com/mischief-merged/NuvioRoid/pull/206)).
- Home no longer re-downloads the details of every watched show on each progress update (#205) ([#205](https://github.com/mischief-merged/NuvioRoid/pull/205)).
- A download notice is no longer dropped when the permission request it was waiting on is abandoned before the prompt appears (#203) ([#203](https://github.com/mischief-merged/NuvioRoid/pull/203)).
- The app no longer asks for the same title details over and over, which made the metadata service refuse requests (#201) ([#202](https://github.com/mischief-merged/NuvioRoid/pull/202)).
- Moving focus to the Finish within chip on Home no longer scrolls the page back to the top (#183) ([#200](https://github.com/mischief-merged/NuvioRoid/pull/200)).
- Finish within no longer labels an unsuitable download as Length unknown, and lengths no longer flash to unknown when the list changes (#183) ([#199](https://github.com/mischief-merged/NuvioRoid/pull/199)).
- Choosing another source before playback starts no longer loses your resume point (#180) ([#198](https://github.com/mischief-merged/NuvioRoid/pull/198)).
- Finish within no longer hangs when a download sits on a stalled or disconnected drive (#183) ([#197](https://github.com/mischief-merged/NuvioRoid/pull/197)).
- Finish within counts the time left correctly for titles synced as a percentage and for watched titles (#183) ([#196](https://github.com/mischief-merged/NuvioRoid/pull/196)).
- Two download recovery tests no longer fail now and then on a busy machine (#187) ([#195](https://github.com/mischief-merged/NuvioRoid/pull/195)).
- First sign-in to a Jellyfin or Emby server no longer sends the password to a different address the server redirects to; the new address is shown instead (#179) ([#194](https://github.com/mischief-merged/NuvioRoid/pull/194)).
- A quit that fails or is cancelled part-way no longer leaves a start fresh or server switch stuck, the app refusing downloads, or the screen waiting forever (#190) ([#193](https://github.com/mischief-merged/NuvioRoid/pull/193)).
- Closing the player can no longer reset your place on a home server, restarting the same item no longer stops its new session, and player controls can no longer reach the player while it is being closed (#180) ([#192](https://github.com/mischief-merged/NuvioRoid/pull/192)).
- The navigation selection always matches the screen shown, tab switches no longer snap back, and tooltips match their action and stay off disabled controls (#184) ([#191](https://github.com/mischief-merged/NuvioRoid/pull/191)).
- The keyboard focus ring now always matches what Enter acts on, player controls hide again while one has focus, arrow keys adjust a focused slider, and Tab cannot reach hidden player controls (#181) ([#186](https://github.com/mischief-merged/NuvioRoid/pull/186)).
- Download notifications no longer risk a crash at quit, are skipped safely in an unregistered copy of the app, follow the right profile, and do not announce a season as ready while an episode is still downloading (#182) ([#185](https://github.com/mischief-merged/NuvioRoid/pull/185)).
- Keyboard users can now see which item is selected: a focus ring on cards, rows, dialogs and player controls (#79) ([#174](https://github.com/mischief-merged/NuvioRoid/pull/174)).
- The auto-download rule dialog now names the download profile it uses and where to change it (#170) ([#172](https://github.com/mischief-merged/NuvioRoid/pull/172)).
- The account data lifecycle tests no longer fail at random (#162) ([#171](https://github.com/mischief-merged/NuvioRoid/pull/171)).

## [1.1.39.2] - 2026-12-05

### Added

- Surprise me keeps a few recommended titles downloaded; skipping one removes it and it does not come back ([#168](https://github.com/mischief-merged/NuvioRoid/pull/168)).
- Download profiles (Laptop, TV, Best available and your own) with a settings page for defaults; the old quality and bitrate choices move under Advanced ([#167](https://github.com/mischief-merged/NuvioRoid/pull/167)).
- After a season download of a show that is still airing, the app offers to keep downloading new episodes ([#164](https://github.com/mischief-merged/NuvioRoid/pull/164)).
- Auto-download rules can mix random watched episodes, the latest released ones and the next unwatched ones ([#163](https://github.com/mischief-merged/NuvioRoid/pull/163)).

### Fixed

- A download that turns out far larger than its listed size is stopped and the next source is tried ([#166](https://github.com/mischief-merged/NuvioRoid/pull/166)).
- Desktop controls answer the accessibility press action again ([#165](https://github.com/mischief-merged/NuvioRoid/pull/165)).

## [1.1.39.1] - 2026-11-26

### Added

- Storage limit for all downloads, with a clean-up list for watched downloads, an optional free-space floor per drive, and an optional make-room mode that moves the oldest watched downloads to the Trash; everything goes to the Trash with Undo (#120) ([#152](https://github.com/mischief-merged/NuvioRoid/pull/152)).

### Changed

- Updated to the latest upstream Nuvio Desktop, adding keyboard and gamepad navigation across the desktop app, a faster home screen and startup, subtitle styling fixes, separate Jellyfin and Emby sign-ins per profile, and JDK 25 packaging ([#150](https://github.com/mischief-merged/NuvioRoid/pull/150)).

### Fixed

- The player no longer locks up on Starting playback while audio plays on series with many episodes; controls no longer carry embedded pictures and start-up work stays off the main thread (#153) ([#155](https://github.com/mischief-merged/NuvioRoid/pull/155)).
- Gamepad focus stays on the chosen source in the player Sources popup instead of jumping to the header, and the archive message now says held files wait 7 days before moving to the Trash (#127) ([#151](https://github.com/mischief-merged/NuvioRoid/pull/151)).
- Downloads, partial files, rejected files and subtitle folders are never deleted for good: anything removed goes to the Trash or the holding folder, and a partial is kept until its replacement is safely in place (#126, #76) ([#149](https://github.com/mischief-merged/NuvioRoid/pull/149)).

## [1.1.38.1] - 2026-11-23

### Added

- Subtitles are ready before playback starts ([#104](https://github.com/mischief-merged/NuvioRoid/pull/104)).
- Offline first: downloaded copies play without internet and pages keep working offline ([#66](https://github.com/mischief-merged/NuvioRoid/pull/66)).
- Trip ready: offline hours at a glance and a Fill for my trip button ([#100](https://github.com/mischief-merged/NuvioRoid/pull/100)).
- Mini player: keep browsing while a video plays in a small window (macOS) ([#135](https://github.com/mischief-merged/NuvioRoid/pull/135)).
- Travel mode for plane and Starlink Wi-Fi, with network rules re-checked after the Mac wakes ([#105](https://github.com/mischief-merged/NuvioRoid/pull/105)).
- Player basics: media keys, Now Playing, keyboard shortcuts and auto-hiding controls ([#102](https://github.com/mischief-merged/NuvioRoid/pull/102)).
- Downloads keep going in the background when the window closes, with a menu bar progress item and a check before quitting; the Mac stays awake only while data is arriving ([#64](https://github.com/mischief-merged/NuvioRoid/pull/64)).
- The downloads list can be rebuilt from the files already on disk, with a Find downloads on disk button ([#98](https://github.com/mischief-merged/NuvioRoid/pull/98)).
- Sleep timer for the player ([#108](https://github.com/mischief-merged/NuvioRoid/pull/108)).
- A download source that fails or turns out to be a placeholder is replaced by the next untried source by itself, and tried sources are remembered across retries and restarts ([#62](https://github.com/mischief-merged/NuvioRoid/pull/62)).
- Delete after watching can now cover downloads you start yourself, not only automatic ones; a finished title moves to the Trash after the delay unless you tap Keep, and Keep can be undone ([#107](https://github.com/mischief-merged/NuvioRoid/pull/107)).
- Downloads let other apps go first and wait on very slow or blocking networks, judging each host on its own so a good connection is never held back ([#60](https://github.com/mischief-merged/NuvioRoid/pull/60)).
- Automatic source failover during playback: when a source fails to start, stops working mid-play, or turns out to be a short placeholder clip, the player moves to the next ranked source and resumes where playback left off, with a setting to turn it off (on by default on desktop) ([#42](https://github.com/mischief-merged/NuvioRoid/pull/42)).
- Stall and placeholder detection during playback: sources that make no progress at startup or stop responding mid-play are abandoned for the next ranked source, and provider placeholder clips are flagged using link and file-name signs paired with a second check such as a very short length; pausing, seeking, sleep, end-of-file, and going offline do not count as stalls ([#44](https://github.com/mischief-merged/NuvioRoid/pull/44)).
- Complete offline downloads: downloaded titles now keep their subtitles (including on desktop), intro and credits skip times, the season's episode list for the next-episode card, and poster and thumbnail artwork in a folder beside the video, with existing downloads filled in quietly in the background ([#48](https://github.com/mischief-merged/NuvioRoid/pull/48)).
- Offline show and episode pages now render from saved download details when there is no connection, and trailers are hidden while offline ([#48](https://github.com/mischief-merged/NuvioRoid/pull/48)).
- Placeholder detection and re-checking for downloads: transfers whose announced size is far below the source's stated size are stopped early to try the next source, and completed or existing downloads are flagged only when decisive evidence or two corroborating weaker signs agree (far smaller than a clear size claim even at full length, absurdly small for the title's running time, both small and far shorter than the title, or a still/blank picture paired with either a short length or a small file whose length is unknown); a single weak sign on its own is never flagged, a file whose length matches the title is never flagged by the running-time or short-clip checks, and flagged rows show the reason with "Check again" and "Check all downloads" actions without counting as downloaded or removing existing files automatically ([#50](https://github.com/mischief-merged/NuvioRoid/pull/50)).
- Custom download folders and multiple storage locations on desktop: pick where downloads are stored, move all or chosen titles safely to another folder or drive (verified copy before moving the original to the Trash, with recovery after a crash or unplugged drive), and view used and free space per location on the Downloads screen ([#54](https://github.com/mischief-merged/NuvioRoid/pull/54)).
- Automatic download pause on hotspots and Low Data Mode networks on macOS: downloads wait without losing progress and resume automatically on a normal connection (including after a restart), with a setting to turn the pause off and a "Download anyway" override that ends when the network changes ([#56](https://github.com/mischief-merged/NuvioRoid/pull/56)).

### Changed

- Network security: certificates are verified with the macOS trust store, and add-on and download network rules are tighter ([#72](https://github.com/mischief-merged/NuvioRoid/pull/72)).
- Clear empty and error states with a working Retry, and accessible player controls ([#74](https://github.com/mischief-merged/NuvioRoid/pull/74)).
- Downloads screen polish: header icons are easier to see, there is a settings button, and sizes use one GB unit ([#68](https://github.com/mischief-merged/NuvioRoid/pull/68)).
- Downloads use less disk and CPU while running: progress is saved at most every five seconds instead of on every network read, and only the parts of the screen that show progress redraw ([#131](https://github.com/mischief-merged/NuvioRoid/pull/131)).
- Finished downloads are checked frame by frame only when their size and running time cannot already confirm them, one at a time, so completing several downloads no longer slows the app; a file that fails its check goes to the Trash ([#130](https://github.com/mischief-merged/NuvioRoid/pull/130)).
- The app window appears and responds sooner at startup: loading the downloads list and saving the window position no longer run on the interface thread ([#129](https://github.com/mischief-merged/NuvioRoid/pull/129)).
- Updated to the latest upstream Nuvio Desktop, adding Stremio tracking add-ons, keyboard and gamepad navigation, Plex and Silo servers, the redesigned downloads screen, library filters, subtitle improvements, precise seeking, more translations, and memory settings that let an idle app hand memory back ([#128](https://github.com/mischief-merged/NuvioRoid/pull/128)).
- Source ranking now checks release names for title, episode, film year, and audio language: sources that clearly belong to another title, episode, or year are moved to the back of the list (never hidden), subtitle languages are separated from audio languages, and untagged foreign-looking sources no longer count as the chosen audio language ([#46](https://github.com/mischief-merged/NuvioRoid/pull/46)).
- Widened playback placeholder detection to catch clips under ten minutes and under a fifth of the title's running time ([#50](https://github.com/mischief-merged/NuvioRoid/pull/50)).

### Fixed

- Downloads that are receiving data no longer say Waiting for the internet after the connection comes back, and the app notices the connection returning on its own (#144) ([#147](https://github.com/mischief-merged/NuvioRoid/pull/147)).
- Stopping trip queueing now counts the downloads that had already started, and the progress label shows how many are queued (#145) ([#146](https://github.com/mischief-merged/NuvioRoid/pull/146)).
- Marking a finished download as unwatched, or tapping Keep, now stays in effect when you close the player, so it is no longer scheduled for removal again (#139, #141) ([#143](https://github.com/mischief-merged/NuvioRoid/pull/143)).
- Trip planning and download status no longer say you are offline when only the account server is unreachable (#140) ([#142](https://github.com/mischief-merged/NuvioRoid/pull/142)).
- The download folder setting tests no longer read saved downloads on the test machine, so they pass the same way in any order ([#138](https://github.com/mischief-merged/NuvioRoid/pull/138)).
- Add-on searches can run together without crashing the app, and a source that times out stops safely ([#136](https://github.com/mischief-merged/NuvioRoid/pull/136)).
- Desktop account data is never wiped by sign-out, a lost session or an account change: a different account is offered Start fresh, which archives the old data instead of deleting it, and quitting waits for downloads and the player to finish saving ([#133](https://github.com/mischief-merged/NuvioRoid/pull/133)).
- An expired download link is refreshed and the same file resumes instead of starting over ([#94](https://github.com/mischief-merged/NuvioRoid/pull/94)).
- Memory stays bounded during long sessions: caches, lists and player resources that could grow without a limit now have one, the image cache is sized from the available memory, and the app clears its caches if memory stays high ([#132](https://github.com/mischief-merged/NuvioRoid/pull/132)).
- Finished downloaded episodes now count as watched, so automatic downloads move on to the next episodes; only episodes finished on this device count, and unwatching an episode cancels its pending removal ([#118](https://github.com/mischief-merged/NuvioRoid/pull/118)).
- Centred the current episode in the episode page navigation trail to match the links beside it ([#42](https://github.com/mischief-merged/NuvioRoid/pull/42)).
- Avoided a dead-end state on show and episode pages while saved offline details are still loading ([#50](https://github.com/mischief-merged/NuvioRoid/pull/50)).
- Preserved raw binary HTTP responses on desktop so posters and episode thumbnails saved beside downloads are no longer corrupted, and recorded why missing artwork failed so temporary errors retry sooner ([#52](https://github.com/mischief-merged/NuvioRoid/pull/52)).
- Stopped looking up skip times when no skip-intro service is configured, and loaded show details once across a show's episodes with retries if an earlier pass was not ready ([#52](https://github.com/mischief-merged/NuvioRoid/pull/52)).
- Kept the downloads folder and move journals intact when app data is cleared on sign-out, a lost session, or account deletion ([#54](https://github.com/mischief-merged/NuvioRoid/pull/54)).
- Prevented multiple copies of the app from writing to the same data folder at once, kept partial downloads until replacement space checks pass, and prevented downloads, cancellations, or moves from overwriting or permanently deleting user files ([#54](https://github.com/mischief-merged/NuvioRoid/pull/54)).
- Automatically moved on from debrid "not cached yet" notice clips during playback (including manually chosen sources and playback without a known running time), flagged short downloads from uncached sources as invalid, preferred cached sources over uncached ones, prevented notice clips from counting as watched, and kept playing the last source with a notice if all sources were skipped ([#58](https://github.com/mischief-merged/NuvioRoid/pull/58)).

### Security

- Opened download files, partial files, temporary files, sidecar folders, and storage-location markers without following symbolic links, and refused to modify or remove files and folders whose recorded ownership cannot be verified ([#54](https://github.com/mischief-merged/NuvioRoid/pull/54)).

## [1.1.36.1] - 2026-11-15

First downloadable alpha build of NuvioRoid for macOS (Apple silicon), based on upstream Nuvio Desktop 1.1.36 (`Dev` at `c8ee7621`). Installs alongside the official Nuvio app with its own name, icon, and data folder; does not auto-update; not signed with an Apple developer certificate; packaged build does not include Nuvio account sign-in/sync or a Trakt connection.

### Added

- Season download: download every released episode of a season in one action, two at a time, with progress and Stop on the button, ranking sources per episode and trying the next source if a file is bad ([#6](https://github.com/mischief-merged/NuvioRoid/pull/6)).
- Saved download preferences per profile (quality, maximum bitrate, and audio language), with dialogs noting that choices are saved and a "Just this time" option for one-off downloads ([#8](https://github.com/mischief-merged/NuvioRoid/pull/8), [#36](https://github.com/mischief-merged/NuvioRoid/pull/36)).
- Movie and movie collection downloads using the same download dialog, with a checklist for choosing titles in a collection ([#10](https://github.com/mischief-merged/NuvioRoid/pull/10), [#12](https://github.com/mischief-merged/NuvioRoid/pull/12)).
- Global download speed limit ([#14](https://github.com/mischief-merged/NuvioRoid/pull/14)).
- Trakt offline watch queue that saves watches recorded offline and sends them once reconnected, with pending count, "Sync now", and a disconnect warning in Settings > Tracking ([#16](https://github.com/mischief-merged/NuvioRoid/pull/16), [#30](https://github.com/mischief-merged/NuvioRoid/pull/30)).
- Per-show auto-download rules to keep the next N unwatched episodes on disk within a dedicated storage limit for automatic downloads ([#18](https://github.com/mischief-merged/NuvioRoid/pull/18), [#20](https://github.com/mischief-merged/NuvioRoid/pull/20)).
- Optional per-show "Delete after watching" for auto-downloaded episodes, moving watched episodes to the Trash after a delay with Keep, a row countdown, and a "Recently deleted" list ([#22](https://github.com/mischief-merged/NuvioRoid/pull/22)).
- Download file verification before marking a download complete: checks file size, container type, running time, server hash or digest, audio languages, and sample frames near the start and end to catch truncated, blank, or still-image files ([#24](https://github.com/mischief-merged/NuvioRoid/pull/24)).
- "Best match for my preferences" auto-play mode using saved quality, bitrate, and audio language, naming the chosen source on the loading screen and opening the source list with an explanation and preferences link if nothing fits (manual stays the default) ([#26](https://github.com/mischief-merged/NuvioRoid/pull/26), [#36](https://github.com/mischief-merged/NuvioRoid/pull/36)).
- Quality and language preferences in Settings > Playback and a one-time setup prompt for new profiles ([#28](https://github.com/mischief-merged/NuvioRoid/pull/28)).
- Persistent summaries of the last season, movie collection, or movie download run on the Downloads screen until dismissed, showing counts (added, already present, not found, paused, failed) and "Choose another source" for missing or failed titles ([#36](https://github.com/mischief-merged/NuvioRoid/pull/36)).
- Episode pages with still, title, air date, runtime, rating, summary, Play or Resume, mark watched, previous and next episode, season list, and a `Show > Season > Episode` trail linked from downloads, Continue Watching, and the player title ([#38](https://github.com/mischief-merged/NuvioRoid/pull/38)).

### Changed

- Redesigned Downloads screen rows to show what each item is doing, how finished files were verified, plain failure reasons with a next step (including "Choose another source"), named Trash confirmations, unreadable-list errors instead of empty screens, and accessibility labels ([#32](https://github.com/mischief-merged/NuvioRoid/pull/32)).
- Clarified auto-download behaviour: deleting an auto-downloaded episode does not re-download it, rule rows open their settings, results are shown only after saving, and closing the window while downloads are running asks first ([#34](https://github.com/mischief-merged/NuvioRoid/pull/34)).
- Unified English wording across sources, downloads, errors, and settings into one plainer vocabulary ([#36](https://github.com/mischief-merged/NuvioRoid/pull/36)).
- Made the download speed limit easier to find and understand: the Downloads screen displays any active limit with a link to the setting, the setting uses the standard picker with a plain description, and bitrate options name megabits per second with the file-size/quality trade-off ([#36](https://github.com/mischief-merged/NuvioRoid/pull/36)).
- Separated "Playback audio language" and "Download audio language" with an explanation of how they differ, and prefilled the initial download audio language from the playback language for profiles without saved download choices (shown without saving or replacing existing choices) ([#36](https://github.com/mischief-merged/NuvioRoid/pull/36)).

### Fixed

- Kept the refreshed Trakt token when switching profiles mid-refresh instead of signing that profile out ([#2](https://github.com/mischief-merged/NuvioRoid/pull/2)).
- Serialised download state updates across threads, saved the downloads list atomically with a fallback copy and tolerant decoding, and resumed or retried interrupted downloads on launch and reconnect ([#4](https://github.com/mischief-merged/NuvioRoid/pull/4)).
- Showed the "Add Profile" tile and guidance on the first-run profile picker when continuing without an account, with labels and keyboard navigation ([#40](https://github.com/mischief-merged/NuvioRoid/pull/40)).

[Unreleased]: https://github.com/mischief-merged/NuvioRoid/compare/nuvioroid-1.1.45.5...HEAD
[1.1.45.5]: https://github.com/mischief-merged/NuvioRoid/compare/nuvioroid-1.1.45.4...nuvioroid-1.1.45.5
[1.1.45.4]: https://github.com/mischief-merged/NuvioRoid/compare/nuvioroid-1.1.45.3...nuvioroid-1.1.45.4
[1.1.45.3]: https://github.com/mischief-merged/NuvioRoid/compare/nuvioroid-1.1.45.2...nuvioroid-1.1.45.3
[1.1.45.2]: https://github.com/mischief-merged/NuvioRoid/compare/nuvioroid-1.1.45.1...nuvioroid-1.1.45.2
[1.1.45.1]: https://github.com/mischief-merged/NuvioRoid/compare/nuvioroid-1.1.42.1...nuvioroid-1.1.45.1
[1.1.42.1]: https://github.com/mischief-merged/NuvioRoid/compare/nuvioroid-1.1.39.2...nuvioroid-1.1.42.1
[1.1.39.2]: https://github.com/mischief-merged/NuvioRoid/compare/nuvioroid-1.1.39.1...nuvioroid-1.1.39.2
[1.1.39.1]: https://github.com/mischief-merged/NuvioRoid/compare/nuvioroid-1.1.38.1...nuvioroid-1.1.39.1
[1.1.38.1]: https://github.com/mischief-merged/NuvioRoid/compare/nuvioroid-1.1.36.1...nuvioroid-1.1.38.1
[1.1.36.1]: https://github.com/mischief-merged/NuvioRoid/releases/tag/nuvioroid-1.1.36.1
