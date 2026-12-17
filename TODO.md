# Onecast — TODO

Feature ideas that are planned but not started yet. Move an item out of here once it's in progress.

## Bigger features

- [ ] **Background refresh + new-episode notifications** — a daily `WorkManager` job that refreshes
  feeds while the app is closed, with an opt-in notification per podcast when something new lands.
  Refresh only: downloads stay strictly user-initiated (no auto-download).
- [ ] **Android Auto & Wear OS** — move `PlaybackService` to a `MediaLibraryService` with a browsable
  tree (Up Next, Downloads, Subscriptions → episodes). This also gives Samsung's media panel and
  voice assistants something to browse.
- [ ] **Listening stats** — time listened, time saved by speed and skip-silence, top podcasts, a
  streak or weekly chart; grouped One UI cards.

## Smaller polish

- [ ] **Bookmarks / clips** — save a timestamp with a note in the player; share it as a link at that
  time (reuse `ShareEpisode`).
- [ ] **Inbox / "New" view** — unplayed episodes from every subscription, newest first, with quick
  queue / mark-played actions.
- [ ] **Wi-Fi-only downloads** — a Settings toggle; on mobile data, ask before starting.
- [ ] **Smart rewind** — jump back a few seconds when resuming after a long pause (longer pause →
  bigger jump).
- [ ] **Quick Settings tile** (play/pause the current episode) and **launcher app shortcuts**
  (Resume, Up Next, Downloads).
