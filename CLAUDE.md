# Onecast — CLAUDE.md

Android podcast app styled to feel **fully native on Samsung One UI**, built on
[OneUIProject/oneui-design](https://github.com/OneUIProject/oneui-design) (the SESL forks of
AndroidX/Material). Package `be.miro.onecast`, app label "Onecast".

Source lives on GitHub at [minospace/onecast](https://github.com/minospace/onecast),
default branch `main`.

## Critical constraint: View/XML only, never Compose

The One UI look comes from Samsung's **SESL** widget forks (`io.github.oneuiproject.sesl:*`) and
`dev.oneuiproject.oneui.layout.ToolbarLayout`. These are View/XML-based — there is no Compose
equivalent that reproduces the real One UI styling. Do not introduce Jetpack Compose here.

## Build

```bash
export JAVA_HOME="$(/usr/libexec/java_home -v 21)"   # JDK 21
export ANDROID_HOME=/opt/homebrew/share/android-commandlinetools
./gradlew assembleDebug      # → app/build/outputs/apk/debug/app-debug.apk
./gradlew installDebug       # build + install over adb (phone needs USB debugging on)
```

- Gradle wrapper is pinned to **8.7** (AGP 8.5.2 rejects newer Gradle; the Homebrew system
  `gradle` is 9.6 — always use `./gradlew`, never the global binary).
- Android SDK lives at `/opt/homebrew/share/android-commandlinetools` (installed via
  `brew install --cask android-commandlinetools`); `local.properties` points `sdk.dir` there and
  is gitignored — regenerate it if missing: `echo "sdk.dir=/opt/homebrew/share/android-commandlinetools" > local.properties`.
- **Versioning happens only when the user asks to build an APK** — never on an ordinary commit,
  and never on a push alone. The two fields move on different triggers:
  - `versionCode` (int, `app/build.gradle.kts`) **increments by 1 for every request to build an
    APK**, without exception — even if nothing changed since the last build. Don't skip the bump by
    reasoning about what's already in `~/Desktop/onecast_build/`. A push (any branch) does **not**
    bump it; when one request asks for a build and a push, bump once, build the APK first, then
    commit the bump and push, so the pushed code matches the APK. It's the system's upgrade
    counter, not a label: the package manager refuses to install over a higher code, and Play
    rejects a repeat, so every build needs its own — including betas and re-cuts of the "same"
    release.
  - `versionName` (`MAJOR.MINOR.PATCH`) **changes only when the user explicitly says to**, and to
    the value they give. Don't infer a bump from the size of the change; a release can keep its
    name across several `versionCode`s (e.g. successive betas of 2.9.0).
  Mirror whatever you changed into `VERSION.txt` (gitignored local quick-reference of
  `versionCode`/`versionName`) — regenerate it if missing. Don't push yourself unless asked — the
  user normally runs the push.
- **Always log user-visible changes in `releasenotes.txt`** (project root, gitignored): whenever a
  change adds or alters something a user would notice, append one short, user-facing bullet
  describing *what changed for them* (not the implementation). Do this automatically as part of
  making the change — don't wait to be asked and don't ask whether to add it; it is not gated on a
  commit or a push. (Version bumps, by contrast, happen *only* on an APK build — see
  above.) **If `releasenotes.txt` is missing, create it** — that's the normal state right after a
  build, not a mistake. Skip purely internal refactors/chores that a user wouldn't see.
- **`./build.sh`** (gitignored, local only) builds the APK into `~/Desktop/onecast_build/` as
  `Onecast-<versionName>-<versionCode>.apk`, and *moves* `releasenotes.txt` there too (as
  `Onecast-<versionName>-<versionCode>-releasenotes.txt`, beside its APK), so entries
  accumulate between builds and each build starts the next set of notes fresh. It builds a signed
  release when `keystore.properties` is present, otherwise a debug APK (suffixed `-debug`). Bump
  `versionCode` first (see above).
  **The folder holds one build at a time.** If it already has a build in it, the new APK
  *replaces* the old one (the old `.apk` is deleted), and the new `releasenotes.txt` entries are
  *appended* to the release notes already there — the combined file is renamed after the new APK,
  so the notes cover everything since the folder was last emptied. `build.sh` does both itself; if
  you ever place files there by hand, do the same.
  When the user wants *only* the APK, build it with `./gradlew assembleRelease` and move
  `app-release.apk` into that folder under the same name yourself, replacing any APK already
  there and leaving `releasenotes.txt` where it is.
- No emulator/Studio installed by default. A throwaway headless AVD can be created with
  `avdmanager`/`emulator` for verification — see "Testing" below for the gotchas.

## Architecture

```
app/src/main/java/be/miro/onecast/
  data/        Room entities (Podcast, Episode, Bookmark), DAOs, AppDatabase, PodcastRepository
  feed/        ItunesSearchClient (iTunes Search API), RssParser (XmlPullParser), FeedFetcher
  playback/    PlaybackService (Media3 MediaLibraryService), PlayerConnection, MediaItems,
               MediaLibrary (browse tree + voice), ArtworkProvider, ListeningTracker (stats),
               SmartRewind, PlaybackTileService (Quick Settings tile)
  refresh/     FeedRefreshWorker (daily WorkManager refresh), EpisodeNotifications
  download/    EpisodeDownloader (queue + OkHttp), DownloadService (foreground + live
               notification), DownloadStore (files), DownloadNotifications
  widget/      OnecastWidgetProvider, WidgetState — home-screen widget
  launcher/    LauncherProvider, LauncherPlayback, LinkActivity — for the user's own launcher
  ui/          MediaActivity (base), MainActivity (home grid), Format, SquareImageView
    search/    SearchActivity + SearchResultAdapter   — add a podcast (iTunes search + RSS URL)
    podcast/   PodcastActivity + EpisodeAdapter        — detail screen + episode list
    player/    PlayerActivity, MiniPlayerView          — now-playing UI
    newepisodes/ NewEpisodesActivity + adapter         — unplayed episodes from every podcast
    downloads/ DownloadsActivity + DownloadsAdapter    — offline episodes + downloads in flight
    subscriptions/ PodcastGridAdapter
    stats/     StatsActivity, WeekChartView, ListeningStats — listening stats
```

- **MVVM-ish, no DI framework**: `OnecastApp.repository` is the single manually-wired singleton
  (`Context.podcastRepository` extension for convenient access). No Hilt/Koin — keep it that way
  unless complexity genuinely demands it.
- **MediaActivity** is the base class for any screen that needs the player: it owns a
  lifecycle-bound `PlayerConnection` (wraps a Media3 `MediaController`) and exposes `repository`.
- **Single source of truth**: UI observes `PodcastRepository` Flows (Room) directly; no separate
  ViewModel layer was introduced — activities hold minimal state and re-render on Flow emissions
  plus `PlayerConnection.onUpdate` ticks.

## SESL / oneui-design gotchas (don't relitigate these)

- **Menus**: `ToolbarLayout` sets its internal `Toolbar` as the support action bar. Use the
  standard `onCreateOptionsMenu` / `onOptionsItemSelected` Activity callbacks — calling
  `binding.toolbarLayout.toolbar.inflateMenu(...)` directly is silently ignored (the menu never
  appears).
- **Theme**: `AppTheme` must inherit `OneUITheme` (see `values/themes.xml`).
- **Stock AndroidX must be excluded**: the `configurations.all { exclude(...) }` block in
  `app/build.gradle.kts` removes the real `androidx.appcompat`/`core`/`recyclerview`/etc. and
  `com.google.android.material` so only the SESL forks remain on the classpath. If you add a new
  dependency that pulls in stock AndroidX transitively, add a matching exclude or you'll get
  duplicate-class errors or the wrong (non-One UI) widget styling.
- **Child placement** inside `ToolbarLayout`/`DrawerLayout` uses `app:layout_location`, an enum:
  `main_content` (0), `appbar_header` (1), `footer` (2), `root` (3), `drawer_header` (4),
  `drawer_panel` (5). The mini-player lives in `footer`.
- **Navigation/back button**: `setNavigationButtonAsBack()` on detail-style screens.
- **Design system: "One UI 9 Style"** (the user's own design system). Every screen is a grey
  **page** (`bg`: #F2F2F2 light, pure black dark) with content grouped on rounded **surface** cards
  (`surface`: white / #171717, `radius-lg` 26dp, inset by the 12dp gutter). Floating things (sheets,
  the mini-player) are `surface-raised` (white / #242424). Tokens live in `values/colors.xml` +
  `values-night/colors.xml` as `app_<token>` (`app_surface`, `app_surface_raised`,
  `app_surface_container`, `app_divider`, `app_outline`, `app_danger`, `app_primary`,
  `app_primary_text`), shape/spacing in `values/dimens.xml` (`gutter`, `radius_sm/md/lg/xl`), and
  the type scale + rows/buttons/chips as styles in `values/styles.xml` (`Onecast.Text.*`,
  `Onecast.Row`, `Onecast.IconButton`, `Onecast.Button.Tonal/Filled/Text`, `Onecast.Chip`) — use
  those rather than setting sizes or colours on a view by hand.
  - The page colour comes from overriding SESL's own `sesl_background_color_light/dark` (which
    `oui_background_color` points at), so the whole `ToolbarLayout`, window and system bars follow
    without any view walking; `sesl_round_and_bgcolor_*` / `sesl_action_bar_background_color_*`
    point at it too, so app bar and content are one page. SESL text colours
    (`sesl_*_text_color_*`) and the blue (`sesl_primary_color_*`, `sesl_primary_dark_color_*`) are
    overridden the same way, so preferences, dialogs and menus pick up the design system's values.
  - **List groups**: a `RecyclerView` gets `ui/GroupedListDecoration` with a `groupOf(position)`
    lambda (equal keys next to each other = one group, `null` = not grouped). It paints each row's
    rounded surface + ripple and the inset hairlines at draw time (so corners stay right through
    diffs), and puts 12dp between groups. Rows use `style="@style/Onecast.Row"` (12dp side margins,
    20/16dp padding, 64dp min height; `Onecast.Row.TrailingButton` when it ends in a 48dp icon
    button). A lone grouped row outside a list uses `GroupedListDecoration.applySingleRow(view)`.
    Rows inside a sheet aren't grouped — the sheet is the surface.
  - Touch targets are ≥48dp (`Onecast.IconButton`; chips are 48dp views with a 36dp inset pill).
  - Status is never colour alone: say it in words too (the episode meta line's "Now playing" /
    "Played") or change the shape (outline vs filled check).
  - Confirmation dialogs: the **title is the question** ("Delete this download?"), the message one
    sentence of consequence, the confirm button repeats the verb. Destructive ones use
    `AlertDialog.Builder.showDestructive()` (`ui/Feedback.kt`) for the `danger` button colour.
  - Anything the user can take back (marking played, Up Next changes) confirms with
    `showUndo(...)` — a snackbar with Undo (from inside a sheet it's placed above the sheet, which
    would otherwise hide it) — and restores the exact prior state
    (`PodcastRepository.restorePlayedState`, `queueSlot`/`restoreQueueSlot`).
  - Toolbars carry **at most one action icon plus More options**; everything else goes in the
    overflow menu. List screens and the custom podcast editor use the expanded app bar; search stays collapsed.
    The editor is built like Settings: section labels and grouped rows, each field a title with a
    bare `Onecast.RowField` under it (the row is the field's container and takes its taps).
  - Settings' `PreferenceFragmentCompat` cards are the same groups: `ui/SettingsActivity` paints
    the list `app_surface` and recolours SESL's private rounded-corner painters to the page colour.
  - In that card style a card's *bottom* corners are drawn by the next section header, so the
    last card needs something after it: `settings.xml` ends with an empty `list_end`
    `PreferenceCategory` for that. Keep it last; bottom padding on the list doesn't help (the
    padding just shows the white list background).
- **AMOLED pure-black mode** (Settings → "Pure black dark mode"): the dark page is already pure
  black, so this option turns the grouped **surfaces** black too, for an all-black look. Code that
  paints a group surface reads `AmoledTheme.surface(context)` (black when active, else
  `app_surface`) — `GroupedListDecoration` does; Settings flattens its cards instead
  (`seslSetRoundedCorner(false)`, `seslSetFillBottomEnabled(false)`, clearing the
  `"preferencecategory"` subheader backgrounds); the Up Next sheet tints its background black.
  Floating surfaces (the mini-player) keep their lift. Activities call `recreate()` from `onResume`
  when the active state changed. Only applies while the system is in dark mode.
- **Now-playing cover shape and wavy progress** (Settings → Appearance; both themes, off by
  default). The shape is picked in `ui/CoverShapeDialog`, which shows each one on a real cover. The cover shapes (`ui/player/CoverShape`: circle, squircle, cookie 9/12, flower, clover —
  the design system's ShapedImage set, approximations of the M3 Expressive shapes) apply to the full
  player's artwork, the mini-player's and the artwork flying between them (`ArtFlight`), through
  `CoverShapes.apply(view, shape, radius)`: circle and rounded square clip by the outline; the
  lobed shapes draw into a hardware layer and a `ShapeMask` foreground clears outside the shape
  (an outline only clips to a path from API 33). **Never give a view a concave outline path for
  its shadow** — casting it stalled the render thread for seconds while the artwork resized in the
  shared-element transition (an ANR on the emulator); lobed shapes cast from their largest inscribed
  circle, the squircle from its own (convex) path. Glide loads the art square (`CenterCrop`) —
  the view does the shaping. The M3 mini-player's ring is `OutlineProgressDrawable`, following
  the cover's shape. Wavy progress (`ui/player/WavyProgress`) swaps the player seek bar's track
  and the mini-player's bar/ring for `LinearWavyDrawable` / `OutlineProgressDrawable`, as the bar's
  `android:id/progress` layer (`asProgressLayer`) so the bar sets their level; the wave travels
  while `playWhenReady` and eases flat when paused (`setPlaying`). Both screens re-check the two
  settings on resume/refresh, so no `recreate()` is needed.
- **Colour themes** (Settings → "Colour theme", `ui/ColorTheme`, picked in `ui/ColorThemeDialog`):
  Blue (default), Indigo, Purple, Pink, Red, Orange, Green, Teal and Material You (the wallpaper on
  API 31+, M3 baseline below; it replaced the old "Material You colours" switch, whose
  `expressive_color` preference is still read when no colour was ever picked). Under One UI a colour is
  the *accent only* — page and surfaces stay neutral, so it composes with AMOLED mode; under the
  Material 3 theme it swaps every colour role, tinting backgrounds and cards too. With no colour
  picked, the Material 3 theme uses Material You.
  - The colours are **generated** by `tools/color_themes.py` (HCT; it also checks contrast) into
    `values/colors_themes.xml`, its `values-night` twin `values/themes_colors.xml` and `color/theme_*` — never edit
    those by hand. A new colour goes in the script's `THEMES`, then in the `ColorTheme` enum.
  - A One UI colour sets `?attr/appAccent` (which `colorPrimary`, `colorAccent` and
    `colorControlActivated` all point at) and `?attr/appPrimaryText` (accent *text*, lighter than the
    fill in dark mode). `ThemeOverlay.Onecast.Color` goes with it for what SESL hard-codes blue:
    dialogs (`alertDialogTheme`), `colorPrimaryDark`, progress and pull-to-refresh colours.
  - `ui/ExpressiveTheme.apply()` layers the overlays onto the activity theme — **call it in `onCreate`
    before `setContentView`**, since they only reach views inflated after it. `MediaActivity` does this
    for its subclasses; the other activities do it themselves. Back-stack screens `recreate()` from
    `onResume` on change, same as AMOLED.
  - **Nothing should reference `@color/app_primary` / `app_primary_text` directly** — use
    `?attr/colorPrimary` / `?attr/appPrimaryText` (or `ExpressiveTheme.accent()` / `accentText()`
    from code), or that element stays blue while the rest of the app moves. The same goes for
    `@color/m3_*`: use the role's attribute (`?attr/m3SecondaryContainer`…), or it keeps the
    wallpaper's colour. But a **text colour or ripple the theme hands to SESL**
    (`android:textColorPrimary/Secondary`, `colorControlHighlight`) must be a colour list without
    `?attr` in it: SESL's preferences load those without a theme and the text turns magenta. That's
    what the generated `color/theme_*` files are for.
  - The home-screen widget is the deliberate exception: it's always Material You on API 31+ and
    ignores this setting, because a launcher-hosted widget can't read the app's theme or settings at
    inflate time.
- **Now-playing tint** (Settings → "Tint now playing with the cover", on by default): the full
  player's background wash from the cover's colour. Off, it's the plain page colour.
- **Material 3 theme** (Settings → "Material 3 theme", off by default): swaps the whole One UI 9
  Style look for the user's **Material 3 design system** (artifact "Material 3"): M3 colour roles
  for page/cards/text/dividers/accent and the M3 corner scale. It's `ThemeOverlay.Onecast.Material3`,
  layered on by `ExpressiveTheme.apply()` (same call, same "before `setContentView`" rule) followed
  by the colour theme's roles. Mapping: page → `surface`,
  groups/cards → `surface-container`, raised → `surface-container-low`, fields/chips/tonal →
  `surface-container-highest`, divider → `outline-variant`, danger → `error`; corners sm 8 / md 16 /
  lg 24 / xl 28 / chip 8, artwork 16 (grid) / 28 (player). The roles are attributes (`?attr/m3*`), by default the `m3_*` colours: the system's own M3 roles on API 34+
  (`values-v34`), tonal-palette approximations on 31–33 and the M3 baseline below.
  - This works because **every design token is also a theme attribute** (`?attr/appPage`,
    `appSurface`, `appSurfaceRaised`, `appSurfaceContainer`, `appDivider`, `appOutline`,
    `appDanger`, `appOnPrimary`, `appRadiusSm/Md/Lg/Xl/Chip`, `appRadiusArtwork/ArtworkLarge`,
    `appSubheaderColor` (accent under M3) in `values/attrs.xml`; `AppTheme` points
    them at `app_*`/`radius_*`). **Reference the attribute, never `@color/app_*` or
    `@dimen/radius_*`**, and from code use `ui/DesignTokens` (or `AmoledTheme.surface`), or that
    view stays One UI under the M3 theme. The home-screen widget is again the exception.
  - **Components swap too, not just colours.** Layouts pick buttons, chips, fields and player
    controls through **component style attributes** — `style="?attr/onecastButtonFilledStyle"`,
    `…TonalStyle`, `…TextStyle`, `onecastChipStyle`,
    `onecastChipPairStartStyle` / `…PairMiddleStyle` / `…PairEndStyle`, `onecastButtonPairStartStyle` / `…PairEndStyle`,
    `onecastSearchBarStyle`, `onecastLinearProgressStyle`, `onecastSliderStyle`,
    `onecastPlayerPlayStyle` / `…PlayIconStyle` / `…PlayLabelStyle` / `…SkipStyle`,
    `onecastMiniPlayStyle` / `…SkipStyle` (`attrs.xml`).
    `AppTheme` maps them to the One UI styles (`Onecast.Button.*`, `Onecast.Player.*`…), the overlay
    to `Onecast.Material3.*`: 40dp pill buttons with label-large text, 40dp filled pill chips,
    a 56dp search bar, a connected button group in the player (76dp-tall
    pill skips either side of a wide "▶ Play" pill that takes the rest of the row; the play button is
    a `LinearLayout` of icon + label so One UI can hide the label and stay a circle), the M3
    switch (`switchStyle`). **New buttons/chips use the `?attr/onecast…Style` form, never
    `@style/Onecast.Button…` directly**, or they stay One UI. Styles carry layout sizes too, so a
    view using one shouldn't set its own width/height/margins/background.
  - What a style can't do lives in `ui/Material3` (every call a no-op unless the theme is on): the
    M3 Expressive slider (`styleSlider` — custom track/handle drawables on SESL's `SeekBar`, handle
    never auto-hides), the play button's pill ↔ square morph (`morphPlayButton`: pill while paused, rounded square
    while playing — the M3 toggle's selected shape), the M3 large app bar (`styleAppBar`: SESL's
    expanded bar cut to the toolbar row + 88dp, the row moved to the top and a 28sp title at the
    bottom-start; on Home, which has no back button, the row shares the title's line instead (bar =
    row + 24dp, see-through toolbar). It re-asserts the height after every layout because
    `ToolbarLayout.resetAppBar` puts SESL's back, so **anything set there must be a no-op when
    nothing changed** — a `minHeight` or padding set each time (SESL re-pads the overflow button on
    every layout) lays the screen out forever. `alignOverflow` therefore only shifts what the ⋮
    button *draws*, to end 16dp from the edge like the title starts), the M3 snackbar (`styleSnackbar`, via `Snackbar.showStyled()` — always show
    snackbars through it), the **loading indicator** (`LoadingIndicatorDrawable`, a morphing shape:
    `styleLoading` swaps it into indeterminate ProgressBars, `styleRefresh` onto SESL's
    pull-to-refresh disc, driven by SESL's own progress drawable) and the **press motion** (`decorate`, plus `buttonGroup` for
    connected groups). `styleAppBar` and `decorate` run from `onStart` for every activity
    (`OnecastApp`). Home swaps the toolbar "+" for a 64dp pill extended FAB (`add_fab`, lifted above
    the mini-player; `MiniPlayerView.extraSpace` keeps the grid clear);
    Settings → "Add podcast button" (M3 only) hides it and puts the action in More options. The mini-player becomes a
    primary-container pill with round artwork ringed by the progress (`OutlineProgressDrawable`).
  - **Press motion** (`ui/Material3Motion`): any button whose background has an `@id/m3_shape`
    `GradientDrawable` layer (inside a ripple, optionally an inset) squishes its corners while
    pressed and springs back; give new M3 button drawables that layer id. In a button group
    (player skip | play | skip, and the connected pairs) the pressed button also widens while its
    neighbours narrow, never below what their label needs. A `Shape` keeps a resting radius, so the
    play/pause morph and the press squish don't fight. The touch listener never consumes events.
  - **Connected groups** (`Material3.connectedGroup`; sleep timer | Up Next | bookmarks, speed | mark as played):
    40dp, 2dp apart, round outside and 8dp corners at the seam (`Shape.seam`). Tonal, filled with
    the accent while `isSelected` (a timer runs, the episode is played); the label changes too, or for the
    icon-only mark as played, the icon (check vs filled check).
  - List groups are **segmented** under M3 (each row its own card, 24dp outer / 6dp inner corners, 3dp
    gaps, no hairlines) through `appListInnerRadius` / `appListRowGap` / `appListDividers`, read by
    `GroupedListDecoration`. Settings follows suit: `SettingsActivity.segmentForMaterial3` turns
    SESL's cards off and adds a `GroupedListDecoration` grouped by `PreferenceCategory`; category
    labels come from `android:listSeparatorTextViewStyle` (`Onecast.Material3.ListSeparator`, accent).
  - SESL's page colour is resource-fixed, but each piece has a theme hook the overlay re-points:
    `roundedCornerColor` (content corners), `appBarLayoutStyle` / `collapsingToolbarLayoutStyle` /
    `toolbarStyle` (`Onecast.Material3.*`; the collapsing toolbar and toolbar have `values-night`
    twins for their dark parents), `android:colorBackground`, status/navigation bar colours. The
    window background lives in a separate `…Material3.Window` overlay so the translucent full player
    keeps its transparent window.
  - With pure-black mode on (dark), `…Material3.PureBlack` makes the page black too.
  - **Dialogs**: build every dialog with `DialogBuilder` (`ui/Feedback.kt`), never
    `AlertDialog.Builder`. The overlay's `alertDialogTheme` (`ThemeOverlay.Onecast.Material3.Dialog`,
    with a `values-night` parent twin since SESL's dialog themes aren't DayNight) gives every
    AlertDialog `layout/m3_alert_dialog` (keeps SESL's view ids), the 28dp `surface-container-high`
    container, a 32% scrim and the slide-in/out motion. SESL's `AlertController` then forces its own
    look in code — bottom gravity, One UI paddings and text sizes, button dividers, and it re-applies
    the paddings after the first layout — so `Material3.styleDialog` undoes that (centred, 280–560dp
    wide, re-applied after each layout). `DialogBuilder.create()` calls it; dialog fragments
    (Settings' list pickers) get it from the `FragmentLifecycleCallbacks` `OnecastApp` registers.
  - **Menus**: the M3 toolbar's `popupTheme` (`ThemeOverlay.Onecast.Material3.Popup`) and the
    overlay's `popupMenuStyle` (for `PopupMenu`) give a 28dp-cornered `surface-container`
    menu that opens in 120ms (keep it that quick, no per-item animation). The items are
    `ui/OverflowMenuItemView`, put in every popup menu by our `layout/sesl_popup_menu_item_layout.xml`
    **replacing SESL's layout of that name** (compare the two when updating SESL): 44dp pills with
    14sp medium labels, a checked item filled `tertiary-fixed-dim` with a leading check, a plain
    divider between groups. Under One UI the class does nothing. Destructive items sit last in their
    own `<group>` with a divider (`MenuCompat.setGroupDividerEnabled`, M3 only). The podcast menu
    drops Refresh under M3 to stay within 7 items (pull-to-refresh does the same).
  - `decorate` (onStart, every activity) walks the screen for all of the above; a sheet's content
    is inflated later, so sheets call `Material3.decorateTree(view)` from `onViewCreated` — do the
    same in any new sheet or dialog fragment with spinners or M3 buttons.
  - Messages: use `showMessage(context, …)` (`ui/Feedback.kt`), never `Toast` directly — under M3 it's
    a snackbar on the screen (above the FAB / mini-player), otherwise a toast. Pass the activity
    (a `WeakReference` from app-scoped work); with an application context, or a screen that's
    closing, it falls back to a toast.
  - Choice dialogs use `layout/m3_select_dialog*` (via `Onecast.Material3.AlertDialog`) with the
    animated M3 radio `drawable/m3_radio`; sheet and empty-state titles use
    `?attr/onecastHeadlineStyle` (title-large under M3).
  - Not themed: the typeface (stays the device font).
  - Back-stack screens compare `ExpressiveTheme.signature()` in `onResume` and `recreate()` on change.
- **Bottom sheets** (`ui/queue/QueueSheet`, the Up Next queue): the SESL Material fork ships
  `BottomSheetDialogFragment`, so use it — there's no One UI sheet in oneui-design. Two things to
  copy: the fragment's own theme (`Onecast.BottomSheetDialog`) only strips the modal's background so
  `@drawable/bg_bottom_sheet` (`surface-raised`, `radius-xl` top corners) shows through, and the content is inflated with
  `inflater.cloneInContext(requireActivity())` — a dialog theme is applied *on top of* the
  activity's, so inflating with the dialog's context would override the One UI day/night colours and
  the colour theme overlay with Material's defaults. AMOLED is handled by tinting the sheet
  background black in `onViewCreated` (no view walking needed — the sheet paints its own surface).

## Playback gotchas

- Podcast audio URLs are almost always multi-hop tracking redirects (e.g.
  `tracking.swap.fm → byspotify → podtrac → cdn`), frequently crossing http↔https. ExoPlayer's
  `DefaultHttpDataSource` must have `setAllowCrossProtocolRedirects(true)` (wired in
  `PlaybackService.onCreate`) or playback fails with a generic "Source error". Manifest also
  needs `android:usesCleartextTraffic="true"`.
- That same redirect chain is the bulk of the wait before the first sound, and ExoPlayer opens a
  URL several times per episode (header read, then again from a byte offset on every seek/resume,
  and after a network hiccup). `RedirectCachingDataSource` wraps the data source and remembers
  where each URL landed, so only the first open pays the chain; entries are process-scoped and a
  failed shortcut falls back to the original URL, because CDN links are often signed and expire.
- **Video episodes** (`playback/VideoMode`): a video podcast almost always ships *one* enclosure
  (`type="video/mp4"`) carrying both tracks — a separate audio file only appears via Podcasting 2.0
  `<podcast:alternateEnclosure>` or Media RSS. So switching between watching and listening is mostly
  a **track-selection** change (`setTrackTypeDisabled(C.TRACK_TYPE_VIDEO, …)`), and only swaps the
  media item when the two sources are genuinely different files. Both URLs ride along in the media
  item's metadata extras (`MediaItems`), so the player screen can switch without a database read.
  Video is transient, never persisted: every episode starts as audio, and `PlaybackService` clears
  the flag on a media-item transition *to a different episode id* (a source swap keeps the id).
  Settings → "Preload video" keeps the video track enabled while listening so switching is instant;
  turning it off means re-enabling the track mid-episode, which re-buffers. **A video renderer
  failure must never cost the audio** — `VideoMode.recoverFromError` catches the renderer-level
  `ExoPlaybackException`, disables video and re-prepares, because an ExoPlayer error otherwise stops
  the whole episode (seen for real: a device with no free/capable H.264 decoder).
  The player draws into a `TextureView`, not a `SurfaceView`: the player screen is a sheet the user
  drags and fades, which a surface wouldn't follow.
- A `BroadcastReceiver`'s `Context` (including `AppWidgetProvider.onReceive`, even after
  `goAsync()`) is **bind-restricted** — `MediaController.Builder(context, token).buildAsync()`
  throws `ReceiverCallNotAllowedException` if given the receiver's own context. Always pass
  `context.applicationContext` when connecting a `MediaController` from a receiver (see
  `OnecastWidgetProvider`).
- **Sleep timer** (`playback/SleepTimer`): a process-wide `StateFlow`, set by the player screen
  and driven by `PlaybackService` (screen and service share a process; the timer isn't persisted).
  A countdown runs only while playing, on the service's 500ms tick, and fades the ExoPlayer's
  volume over its last 10s; shake-to-restart listens to the accelerometer only while a countdown
  runs. "End of episode" works by lining *nothing* up behind the current episode (`syncUpNext`
  bails), so the player reaches `STATE_ENDED`, which marks it played and loads the next one
  paused. "End of chapter" is a target position in the current episode.
- **Per-podcast playback settings** (`Podcast.playbackSpeed` / `skipIntroSeconds` /
  `skipOutroSeconds`, 0 = off; the sheet `ui/podcast/PodcastSettingsSheet`): the service follows
  the playing episode's podcast row (`followPodcast`), applying speed and intro when a *different*
  episode starts (not on an audio/video source swap) and a changed speed at once. An episode with no
  podcast speed starts at `AppSettings.playbackSpeed`, which follows the speed chip. The outro is
  skipped only when playback *runs into* it (a seek into it is left alone).
- **Smart rewind** (Settings → Playback, on by default; amounts in `playback/SmartRewind`): the service
  rewinds on resume by how long ago the episode was *last heard*: `lastHeard` in memory,
  `episodes.lastHeardAt` across processes. Every way of resuming goes through `SessionPlayer`'s
  `play()`, the end of a suppression (a call) or `followPodcast`; the first call claims the rewind,
  so it can't happen twice. A seek while paused sets it to 0: the user picked that spot. The rewind
  saves `lastHeardAt` at once, or pausing before it buffers makes the next process rewind again.
- **Launcher integration** (`launcher/`): `LauncherProvider` answers the user's own launcher
  (`../material_launcher`, `data/OnecastRepository.kt` there): the loaded episode, search, a shelf of
  episodes to go on with, and play/pause/skip/queue through `call()`. It's exported, and checks the
  caller's package *and* signing certificate, because the two apps have different keys. If the
  launcher ever gets a new key, add its SHA-256 to `LAUNCHER_CERTIFICATES`. The apps are released
  separately, so only ever add columns and methods. Starting playback from the background works
  because the visible launcher holds the provider. `LinkActivity` opens `onecast:player` and
  `onecast:podcast/<id>`.
- **Quick Settings tile** (`PlaybackTileService`) shows `WidgetState`, like the widget, and toggles
  through a `MediaController`. **App shortcuts** are static (`res/xml/shortcuts.xml`); Resume and
  Up Next are actions `MainActivity.handleShortcut` takes, Downloads opens with Home behind it.
- **Bookmarks** (`data/Bookmark`, `ui/player/BookmarkSheet`) belong to an episode and go with it on
  an unsubscribe. A shared one is the episode's *audio* URL with a `#t=<seconds>` media fragment,
  because feeds' web pages aren't stored.
- Skip silence (`ExoPlayer.skipSilenceEnabled`) and volume boost (a `LoudnessEnhancer` on the
  player's audio session) follow their preferences live through a prefs listener in the service.
- `PlaybackService` persists resume position periodically and on play/pause changes, and
  auto-marks an episode played on `Player.STATE_ENDED`. The home-screen widget mirrors playback
  state via `WidgetState` (a SharedPreferences snapshot) updated from the same player listener —
  keep both in sync if you touch the listener.

## Media library (Android Auto, Wear OS, voice)

`PlaybackService` is a `MediaLibraryService`; `playback/MediaLibrary` is its callback: root → Up Next,
Downloads, Podcasts → episodes, plus search and "play …" requests.
- A playable item's media id is the **episode id**, the same as the app's own items. An item from
  outside arrives *without a URI*, which is how `onSetMediaItems` tells it from the app's own (those
  pass straight through). It's then looked up and started as a tap in the app would:
  `VideoMode.startFresh`, resume position, `onEpisodeStarted`. Only one item is ever set, because Up
  Next owns what follows; *adding* an item from outside adds it to Up Next.
- Android Auto only loads `content://` artwork, so browse items point at `ArtworkProvider` (exported,
  read-only, addressed by database id, never by URL). Icons used there or in notifications must not
  carry a `?attr` tint.
- **Android Auto is labelled experimental** (Settings → "In the car", README, release notes) because
  the user can't test it in a car. Keep the label in stable releases too, until the user says otherwise.
- Android Auto hides apps that weren't installed from Play until its developer setting
  "Unknown sources" is on.
- To test without a car: a separate app using the framework's `android.media.browse.MediaBrowser`
  takes the same path as Auto.

## Background refresh and new-episode notifications

`FeedRefreshWorker` runs once a day (Settings → "Refresh in the background", on by default;
`OnecastApp` keeps the schedule in step with the preference). It **only refreshes, never downloads**.
Notifications are opt-in per podcast (`Podcast.notifyNewEpisodes`, in the podcast settings sheet) and
only this job sends them, not a refresh in the open app. What counts as new is
`PodcastRepository.refresh`'s return value: inserted *and* dated after everything already there, so a
first fetch or a feed that changes all its guids doesn't notify.

## Listening stats

`ListeningTracker` measures uninterrupted runs in `PlaybackService`; anything that breaks one (pause,
seek, other episode, speed or skip-silence change) must stop and restart it. Silence saved is the
position's advance beyond `time × speed`, so an unreported seek would show up as saved time. Rows in
`listening_days` are per day and **feed URL**, with name and cover copied in, so they outlive an
unsubscribe; they're in the backup, and a restore takes the higher value per day (safe to repeat).

## In-app updates

`update/` checks the repo's GitHub releases (public API, no token) and installs a newer APK:
`UpdateChecker` → `UpdatePrompt` (dialog, "Install unknown apps" permission) → `UpdateInstaller`
(download to `cache/updates/`, SHA-256 against GitHub's asset `digest`, signer check against the
installed app, then the system installer via the FileProvider — the user always confirms).
- It finds builds **by asset file name**: `Onecast-<versionName>-<versionCode>.apk` (what
  `build.sh` produces), comparing the `versionCode` from the name with the installed one. Keep that
  naming when uploading releases, one APK per release, or the app won't see the update.
  Pre-releases count as betas and are only offered with Settings → "Include beta versions".
- The UI is its own screen, `ui/UpdateActivity` ("Software update", Settings → About; the daily
  check's snackbar opens it too): installed version, status + last-checked time, one button that
  checks or installs, what's new in the found version, and the auto-check / beta switches. What a
  check found is kept in `AppUpdates.available` so the screen and the Settings row agree.
- Only release-signed builds can update this way; a debug build says so instead of downloading.
- The daily check's bookkeeping lives in its own `app_updates` prefs file, not `app_settings`, so
  backups don't carry it.

## Testing

There's no automated test suite (UI-driven smoke testing only, done manually via adb/uiautomator
during development). If you spin up a headless emulator to verify changes:

```bash
avdmanager create avd -n podcast_test -k "system-images;android-34;default;arm64-v8a" -d pixel_6
emulator @podcast_test -no-window -no-audio -no-snapshot -no-boot-anim \
  -gpu swiftshader_indirect -dns-server 8.8.8.8,8.8.4.4
```

- **`-dns-server` is required** — without it the emulator can't resolve podcast tracking/CDN
  hosts and playback fails with `UnknownHostException`, even though RSS/artwork fetches (simpler
  hosts) succeed.
- **Non-exported activities can't be launched via `adb shell am start`** on API 34+ — drive the UI
  with real taps: `adb shell uiautomator dump` the view tree, locate the target element's bounds,
  `adb shell input tap <x> <y>`. Retry the dump in a loop until the element appears before tapping
  — a dump taken mid-transition is a common source of flaky "tap did nothing" results, not an app
  bug.
- The home-screen widget's actual *rendering* on a launcher can't be verified on the AOSP
  test-image emulator (no widget picker) — that needs a check on a real device/launcher
  (the target is the One UI launcher on the user's Samsung phone).

## Scope

**Implemented**: add podcast (iTunes search + RSS URL), subscriptions grid, podcast detail with
swipe-refresh, streaming playback (background service, lock-screen controls, skip ±, speed),
mini-player + full player with a shared-element artwork transition, mark played (manual/bulk/auto,
with Undo), resume positions, home-screen widget, light/dark following the system, colour
themes (including Material You), an optional Material 3 theme and pure-black dark mode, live search while typing, episode downloads/offline
playback, video podcasts (audio first, with a toggle to watch), in-app updates from GitHub releases, sleep timer, skip
silence + volume boost, per-podcast speed / intro / outro, Podcasting 2.0 transcripts (`feed/TranscriptParser`: VTT, SRT,
JSON, HTML/text; fetched on demand, cached in memory; `ui/player/TranscriptSheet`), OPML import/export
(`data/OpmlManager`; import adds feeds stale and lets the refresh pass fetch them), daily background refresh with
opt-in new-episode notifications, a New episodes list, bookmarks with notes, smart rewind, a Quick
Settings tile and app shortcuts, a browsable library for Android Auto and voice, listening stats, JSON backup export/import in
Settings (`data/BackupManager`: feeds, played/progress keyed by feed URL + guid, Up Next, bookmarks, listening stats,
preferences; import merges and never deletes; local podcasts and downloads are left out).

Planned but not started: see `TODO.md`.

**Downloads**: strictly user-initiated — there is no auto-download and none should be added. An
episode with video asks before downloading: a choice of versions when audio and video are separate
files, otherwise a confirmation that the (much larger) video file is what gets saved;
`episodes.downloadHasVideo` records which one landed on disk.
With Settings → "Download on Wi-Fi only" (on by default) a download on mobile data asks first
(`MediaActivity.enqueueDownload`: start every download through it). One still queued when Wi-Fi drops
fails with "Not on Wi-Fi" and can be retried; the one already running carries on.
`EpisodeDownloader` runs one download at a time off an in-memory queue (progress is far too chatty
to persist; only the finished file's path/size/timestamp land on the `episodes` row).
`DownloadService` exists solely to hold the foreground-service notification that mirrors that queue
— it stops itself the moment nothing is queued or running. A download writes to a `.part` file that
is renamed into place only on success, so a partial file is never mistaken for a finished one; any
failure (HTTP error, truncated transfer, OkHttp read timeout, or the stall watchdog that fires when
bytes stop arriving for 60s) deletes the partial, notifies the user with the reason, and leaves a
retry row on the Downloads screen. `MainActivity` sweeps orphaned files once per process
(`PodcastRepository.pruneDownloads`), which is what catches leftovers from a process death.
