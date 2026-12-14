# QuickNote Editorial

QuickNote 2.0 · Mobile Systems · Bialystok University of Technology

Gonçalo Ferreira (97574) · Pedro Cortesão (97575)

Task 1 adds an opt-in foundation for the existing Kotlin, Android XML, AppCompat and Material Components UI. The baseline was the clean `feat/ui-redesign` branch at `e37e8e6`. Apply these resources view by view. The app theme and its night qualifier both retain `Theme.Material3.Light.NoActionBar`.

## Visual audit

| Area | Baseline findings |
| --- | --- |
| Palette and typography | The nine approved colours already exist in `colors.xml`. Main text and Forest actions have good contrast. Border has very low contrast as the sole input outline. The system typeface is set indirectly through the theme. Labels, headings and buttons specify a mix of sizes and weights inline, with screen headings at 22, 24, 26 or 28sp. |
| Dashboard and note rows | The 52dp search field has a 26dp radius and a Mint fill. The pill-shaped New note action has a matching 26dp radius. Each note row adds a 16dp rounded card, 1dp border, 1dp shadow, repeated Fresh green note icon and 16dp content padding. The title, date and excerpt already give each note a useful reading order. |
| Headers and actions | Back, profile and delete controls use different shapes and sizes. The dashboard has About and New note at the bottom. The editor uses a tonal microphone, a text-based language chevron and a 16dp rounded Save button with 2dp elevation. Mixed filled glyphs and outlined symbols weaken consistency across toolbars and menus. |
| Login and registration | The baseline preserves a clear wordmark and primary action. Fields use hint-only labels, 16dp corners and pale borders. The 16dp submit button, 20–36dp gaps and centred account links create competing groupings. Check label persistence, validation, password masking, IME resizing and wrapping during migration. |
| Account | A rounded bordered profile card contains another pair of rounded fields, including a read-only email presented like an input. The title is 26sp and the save treatment differs from authentication. Long names and addresses need space to wrap. |
| About | Four 16dp bordered cards repeat a green section icon. Author portraits add another rounded container. The scrolled capture shows the tall technology list and long references. Preserve the course credits, portraits and references while flattening the section structure and providing heading semantics. |
| Editor | The scrollable white writing panel and title both use `bg_note_input` with a 16dp radius and border. The inner title looks like a second form. The body, location and attachments share the scroll area, with Save and dictation outside it. Location status and attachment tools can take over a short viewport. Protect focus, reading order, live status and IME access while reducing visual chrome. |
| Attachment thumbnails | The 72dp tinted thumbnail tiles, 12sp text and separate retry/remove actions compete with document content in busy states. Preserve existing screen-reader labels, scroll, retry, remove and preview access. |
| Photo viewer | The black canvas, white dismiss and paging controls, loading and retry states serve an immersive image viewer. Existing 48dp controls are worth keeping. Check contrast and focus against both dark chrome and bright photos when replacing glyphs. |
| Dialogs | The editor uses standard alert layouts for destructive actions, retry and discard, with some action colours overridden by the activity. Dictation uses a choice dialog. Default theme attributes and action hierarchy can differ from adjacent screens. Scope any later dialog styling to the dialog that adopts it. |
| Launcher | Legacy and round WebP assets are provided by density. The adaptive icon uses Fresh green and a raster foreground shared with its monochrome layer. The sheet, ruled lines and lightning bolt form the current mark. Inspect themed and small launcher masks before deciding whether a simplified monochrome asset is warranted. |

### Regression contracts

- `NoteEditorLayoutTest` verifies 48dp targets, non-overlap, scroll reachability, wrapping and absence of language-label ellipsis in portrait, landscape and simulated IME viewports. It also checks the location accessibility heading, visibility and disabled states, IME line modes and system-bar appearance during viewer recreation. These protect usable layout and behaviour.
- The same test explicitly pins current camera, gallery and refresh colours to existing resources, and tests the current exact bottom inset plus padding equation. These assertions couple to presentation. Preserve them in Task 1. When a screen intentionally adopts new tokens, keep equivalent checks for disabled and enabled affordance, readability and safe placement.
- `NoteEditorDictationTest` exercises selector labels and descriptions, chosen language, dialog confirmation and cancellation, and control availability through lifecycle changes. Preserve those semantics, including readable language labels if the current text chevron becomes an icon.
- `ZoomableImageViewTest` checks image fit, centring, zoom and pan bounds, gesture arbitration and viewport changes. Those are viewer behaviour. `PhotoViewerViewModelTest` covers viewer state transitions. Status text and dialog visibility checks also protect user-visible feedback. No screenshot-golden comparison was found in the instrumented suite.

## Design principles

Use flat Paper or Surface backgrounds, with Ink headings and whitespace to mark groups. Use thin horizontal separators within lists, and reserve outlined containers for inputs and interactive boundaries. Use one visually strongest action per context. Use green to express action, focus or useful status. Prefer sentence case and literal, descriptive labels. Keep short uppercase section labels optional. Use icons for identifiable actions, with text when the meaning needs explanation.

### Palette and contrast

The existing colour IDs are the source of truth. Apply the `editorial_*` selectors on the new widgets for state-specific roles.

| Role | Value | Use |
| --- | --- | --- |
| Forest | `#2D6A4F` | Primary fill, secondary action text, focus and meaningful icons |
| Fresh | `#52B788` | Decorative accent and existing brand assets |
| Mint | `#E9F7EF` | Optional selected or tonal surface with Forest or Ink content |
| Paper | `#F8FBF9` | App canvas and inactive secondary fill |
| Surface | `#FFFFFF` | Input or clean content surface, plus inverse primary labels |
| Ink | `#17221D` | Titles, body and default vector stroke |
| Graphite | `#4A5750` | Supporting text, input/outlined button boundaries and disabled labels |
| Border | `#DDE9E2` | Decorative separators and inactive fill |
| Error | `#A62626` | Validation and destructive action, paired with a label or icon |

Ratios below use WCAG relative luminance, rounded to two decimals. The design targets 4.5:1 for ordinary text and 3:1 for meaningful control boundaries, focus cues and icons.

| Pair | Ratio | Intended use |
| --- | --- | --- |
| Ink on Paper / Surface | 15.71 / 16.37 | Body and headings |
| Graphite on Paper / Surface | 7.28 / 7.58 | Secondary text and actionable outlines |
| Surface on Forest | 6.39 | Primary action text, icons and focus stroke |
| Forest on Paper / Mint | 6.13 / 5.79 | Action text and selected indicators |
| Error on Paper / Surface | 6.89 / 7.18 | Errors |
| Graphite on Border / Paper | 6.07 / 7.28 | Legible inactive content |
| Fresh on Surface / Paper | 2.47 / 2.37 | Decoration |
| Border on Surface / Paper | 1.25 / 1.20 | Decorative rules only |
| Mint on Surface | 1.10 | Selected fill, paired with a check, label or announced selected state |

### Typography

`TextAppearance.QuickNote.Editorial.*` styles are explicit and use scalable `sp`. The app's current system typeface remains its default. Plex Sans uses static TrueType files. Framework XML fonts are supported from API 26, with app and framework attributes in the bundled family for AppCompat (API 24–25). The style resources reference the intended weight directly for consistent weight selection on older Android versions. Apply with AppCompat or Material text views and retain Android's system glyph fallback. Test non-Latin user content separately from English, Portuguese and Polish UI labels. IBM Plex Mono is deferred because the current metadata requires no monospaced treatment. [Android font resources](https://developer.android.com/develop/ui/views/text-and-emoji/fonts-in-xml)

| Text role | Size | Weight |
| --- | --- | --- |
| Wordmark | 32sp | SemiBold 600 |
| Screen title | 28sp | SemiBold 600 |
| Editor title | 26sp | SemiBold 600 |
| Note row title | 17sp | Medium 500 |
| Body, including field input | 16sp | Regular 400 |
| Actions | 14sp | Medium 500 |
| Secondary | 13sp | Regular 400 |
| Metadata | 12sp | Regular 400 |

### Spacing, shapes and components

- Use `editorial_space_*` for 4, 8, 12, 16, 20, 24 and 32dp. Use `editorial_screen_margin` (20dp) inside safe system insets. Keep text containers at `wrap_content` where possible, with minimum sizes for controls.
- `Widget.QuickNote.Editorial.PrimaryButton` and `.SecondaryButton` use a 6dp shape, 48dp minimum targets, 14sp action text and zero elevation. The primary is Forest with white content. The secondary uses a single functional outline and Forest content.
- `Widget.QuickNote.Editorial.Input` is a Material outlined `TextInputLayout` with a 4dp shape. Pair it with `.InputText` on its `TextInputEditText` and supply a persistent field label. In the editor, style the writing fields directly as editorial text instead of boxing every paragraph or title.
- `editorial_divider` is a 1dp Border rule. Use 0dp elevation on ordinary surfaces. Allow sensible cropping radii for portraits and thumbnails and familiar geometry for modal surfaces.
- `ic_editorial_*` vectors are 24dp with a 24-unit viewport and two-unit round strokes. Place them within independently sized targets of at least 48 by 48dp. Tint for context, including white on the viewer. Mirror navigation back for RTL.

### Interaction and accessibility

- Provide visible keyboard focus. Primary controls use a white inner stroke on Forest. Secondary controls use a contrasting outline and Material focus feedback. Inputs use a 2dp Forest focus outline, with Error for invalid input. Show a text error and preserve accessible field association.
- Keep ripple feedback for press, Forest content and an explicit state cue for selection, and a quiet fill with Graphite content for disabled controls. Set enabled, checked and selected state through the view APIs so services can announce it.
- Label icon-only actions and announce changes to save, location, dictation and attachment status. Give sections logical headings. Use clear focus traversal, RTL-aware start/end spacing and semantic groups. Exclude purely decorative icons from the accessibility tree.
- Verify 48dp controls, wrapping at 200% font size, TalkBack, keyboard and switch navigation, small width, landscape, IME resizing and system bars in each migration. Prefer reflow to shrinking labels. Keep status text and feedback in its relevant section.

### Assets

- IBM Plex Sans from the upstream `IBM-Plex-Sans.zip` asset in the [IBM Plex v6.4.0 release](https://github.com/IBM/plex/releases/tag/v6.4.0) (tag commit `383c681`). The complete static Regular, Medium and SemiBold TTFs are 200,500, 202,460 and 202,632 bytes respectively (605,592 bytes total). The [SIL Open Font License 1.1](https://github.com/IBM/plex/blob/v6.4.0/LICENSE.txt) and IBM copyright notice are packaged in `app/src/main/assets/licenses/ibm-plex.txt`.
- Fifteen icons from [Lucide v0.468.0](https://github.com/lucide-icons/lucide/tree/0.468.0/icons), covering dashboard (search, plus, user), navigation (arrow-left, info, log-out, x), and editor (mic, camera, image, map-pin, external-link, trash-2, check and chevron-down). SVG paths were preserved and circles, lines, polylines and a rounded rectangle were expressed as equivalent path commands. The packaged `lucide.txt` retains the pinned [Lucide ISC notice](https://github.com/lucide-icons/lucide/blob/0.468.0/LICENSE) and the [Feather MIT notice](https://github.com/feathericons/feather/blob/v4.29.2/LICENSE). No icon library is required at runtime.

## Baseline captures

Captured from the clean baseline APK on the isolated API 35 `QuickNote_Task5_1_API_35` emulator, at its default 1080 × 2400 resolution, before adding resources. Auth fields are blank. About shows the app's built-in course credits. No form was submitted.

- Login at `C:/Users/gomim/AppData/Local/Temp/QuickNote-Editorial-e37e8e6-5580/baseline/01-login.png`
- Registration at `C:/Users/gomim/AppData/Local/Temp/QuickNote-Editorial-e37e8e6-5580/baseline/02-registration.png`
- About at `C:/Users/gomim/AppData/Local/Temp/QuickNote-Editorial-e37e8e6-5580/baseline/03-about.png`
- About, scrolled at `C:/Users/gomim/AppData/Local/Temp/QuickNote-Editorial-e37e8e6-5580/baseline/04-about-scrolled.png`

Main, Note editor and Account require a session, and no sanctioned offline login or seeded preview was available. Populated and empty dashboard, saved-text editor, location/attachment editor and Account are documented from XML and activity code. Capture their fixtures in later tasks using an authorised local or test backend.

## Verification

The debug build and original 147-test Android suite passed on the isolated API 35 emulator. The Android test XML records 147 tests with zero failures, errors or skips. The JVM test task reported `NO-SOURCE`.

A separate, temporary Android probe loaded and rendered all 15 vectors. It resolved Plex weights 400, 500 and 600, checked system fallback for a CJK character outside the bundled font, and checked that a 200% font scale increased text size and reflowed the sample paragraph. The three original TTFs were also checked directly for printable ASCII and Portuguese and Polish accented glyph coverage. API 24–25 compatibility follows the AppCompat resource path and remains to be exercised on-device. Font scaling and assistive-technology checks are still required on each migrated screen.

## Migration sequence

1. **Dashboard.** Align Notes and the account action, simplify search with a persistent accessible label and use a flat, tappable list. Make titles primary, excerpts readable and timestamps quiet. Remove the repeated note glyph. Use dividers as row boundaries and a simple empty message with New note. Preserve filtering, opening, account access and the difference between no notes and no matches.
2. **Editor.** Open a quiet writing surface with the title and body as the document. Use compact top navigation and a restrained bottom action area for dictation language, recording and Save. Place Location and Attachments after the document with headings, short status messages and rules. Keep acquisition, cancellation, retry, undo, map launch, sync, draft protection and keyboard reachability.
3. **Authentication.** Keep a strong wordmark and one form title. Use persistent labels, explicit error/support text and one primary submit action. Keep About and the link between sign-in and registration discoverable.
4. **Account and About.** Use orderly headings and information rows. Present email as read-only information, give the editable name a proper label, and keep Save distinct. Group course credits, people, technologies and references into simple sections. Keep author images as supporting content.
5. **Attachment strip, viewer and dialogs.** Refine thumbnail and state hierarchy. Retain the dark immersive viewer and existing zoom, swipe, dismiss and recovery interactions. Audit alert choices, destructive verbs and colours as each dialog moves over. Keep the launcher mark until a small-size and themed variant review.

Validate layouts before any screen-wide typography rollout. Decide the final launcher monochrome treatment, long-title wrapping, and compact editor action placement with real fixture screens. Physical-device validation of location and dictation remains pending.

## Task 2 · Notes dashboard

The dashboard uses a 32sp Forest wordmark above a thin Forest rule, followed by the 28sp “My notes” heading. The Lucide user button keeps the account menu aligned at the end of the header. Its accessibility label includes the display name when available. Wide windows centre the dashboard in a column up to 640dp wide, which limits line lengths and keeps the header, list and actions aligned.

The outline, focus stroke, white surface and 4dp radius come from the editorial input style. The Search notes label floats while the field is active or contains text. Filtering continues to trim the query and match titles and note content case-insensitively while retaining their order. The empty collection message appears after a successful refresh confirms the empty cache. A search with no matches in a populated collection has its own message. The existing connection and refresh feedback remains in place.

Rows use a dashboard-specific SemiBold variant of the 17sp editorial note title, 14sp Plex Sans previews and 12sp metadata. The title can wrap to two lines next to the end-aligned date. The adapter uses the existing locale-sensitive `dd/MM/yyyy` representation of the last update, and an empty preview leaves no blank text line. Each full row is clickable, with a ripple and a Forest focus outline. The existing `editorial_divider`, spacing tokens and Paper, Ink, Graphite and Border colours provide boundaries and hierarchy.

The About text button uses the Lucide info icon. New note uses the editorial primary button and Lucide plus icon with a 6dp radius and zero elevation. Both stay below the scrolling list or empty message. System bars, display cutouts and the IME contribute to the dashboard's safe area. Below 260dp of usable height, the header yields space to a single search and account row. The keyboard's Search action remains available in landscape with the dashboard visible.

### Visual verification

The captures use the actual dashboard layouts and note adapter on the isolated API 35 emulator, with synthetic Portuguese and Polish text. The PNGs are drawn from a measured layout harness. They show the dashboard content region, with system bars and keyboard omitted. The authenticated Activity was outside the capture scope.

| State | Measured viewport | Local PNG |
| --- | --- | --- |
| Unchanged `b9dc4c9` baseline | 390 × 800dp | `C:/Users/gomim/QuickNote-Reviews/dashboard-b9dc4c9-5580/00-dashboard-baseline.png` |
| Populated | 390 × 800dp | `C:/Users/gomim/QuickNote-Reviews/dashboard-b9dc4c9-5580/01-dashboard-populated.png` |
| Confirmed empty collection | 390 × 800dp | `C:/Users/gomim/QuickNote-Reviews/dashboard-b9dc4c9-5580/02-dashboard-empty.png` |
| Focused search with a matching note | 390 × 800dp | `C:/Users/gomim/QuickNote-Reviews/dashboard-b9dc4c9-5580/03-dashboard-search.png` |
| Landscape | 720 × 405dp | `C:/Users/gomim/QuickNote-Reviews/dashboard-b9dc4c9-5580/04-dashboard-landscape.png` |
| Narrow portrait at 200% font scale | 320 × 720dp | `C:/Users/gomim/QuickNote-Reviews/dashboard-b9dc4c9-5580/05-dashboard-large-font.png` |

Visual review confirmed the Forest search outline and cursor, distinct Lucide icons, consistent row alignment, legible dates and accented glyphs. Long titles and previews use their two-line treatment. At 200%, New note can wrap across two lines inside its full button shape. In landscape the list scrolls above the fixed action bar.

### Dashboard tests

Seven measured layout and binding tests cover row reuse, updated dates, click callbacks, filtered results, loading and confirmed empty states, accessible labels and heading semantics, 48dp targets, and short or large-text viewports. Two live-window tests host the dashboard in the offline About Activity and use the real software keyboard and a touch on New note in portrait and landscape. The harness injects fixtures directly into the dashboard presenter. Manual TalkBack traversal and API 24–25 device testing remain to be exercised.

The requested Gradle command completed on `QuickNote_Task5_1_API_35` at `emulator-5580` with temporary data, snapshots disabled and network isolation. The debug build succeeded and the JVM unit test task reported `NO-SOURCE`. The connected XML reports 156 tests, including all 147 existing tests and the nine dashboard tests, with zero failures, errors or skips.

## Task 2.1 · Dashboard visual refinement

The dashboard uses a 26sp variation of the Plex Sans SemiBold wordmark and a reusable vector of a folded document. The fold uses Fresh as a decorative accent. The account target remains 48dp. It uses a transparent surface, ripple and a focus-only outline.

Rows measure the title and timestamp with their existing type sizes. When the remaining title column is too narrow, the timestamp moves below the full-width title. Previews retain their two-line limit. Search exposes a labelled clear action when the field contains text, including whitespace, and restores the unfiltered list without moving focus out of search.

The dashboard reports loading, confirmed empty and failed refresh from the existing data operations. Cached results remain available after a failed refresh. An unchanged status string stays in the same polite live region while users type. Landscape windows with less than 420dp of usable height display the page heading and place search and Account on one line. Below 260dp, the heading and rule yield space to search and the bottom actions. Both decisions use the available column size after insets.

### Visual review

The API 35 layout harness rendered the dashboard with synthetic notes. The new review files are separate from the Task 2 captures.

- `C:/Users/gomim/QuickNote-Reviews/dashboard-refinement-b9dc4c9-5582/01-dashboard-populated.png`
- `C:/Users/gomim/QuickNote-Reviews/dashboard-refinement-b9dc4c9-5582/02-dashboard-empty.png`
- `C:/Users/gomim/QuickNote-Reviews/dashboard-refinement-b9dc4c9-5582/03-dashboard-search.png`
- `C:/Users/gomim/QuickNote-Reviews/dashboard-refinement-b9dc4c9-5582/04-dashboard-landscape.png`
- `C:/Users/gomim/QuickNote-Reviews/dashboard-refinement-b9dc4c9-5582/05-dashboard-large-font.png`
- `C:/Users/gomim/QuickNote-Reviews/dashboard-refinement-b9dc4c9-5582/06-dashboard-loading.png`
- `C:/Users/gomim/QuickNote-Reviews/dashboard-refinement-b9dc4c9-5582/07-dashboard-failed-refresh.png`

The review covered the focused search and its clear icon, the compact 720dp landscape header, and the 320dp portrait layout at 200% font scale. In the large-text capture the title uses the full row width and the date remains fully visible below it. Loading, confirmed empty and failed refresh each use the same plain status region. The About and New note actions remain visible.

The dashboard suite exercises both measured layouts and real IME interaction in a test window. The two added tests cover clearing search with focus retained and refresh failure with and without cached notes. Manual TalkBack traversal and testing on API 24–25 remain outside this verification.

The requested Gradle command completed on the isolated API 35 `QuickNote_Task5_1_API_35` emulator at `emulator-5582`. The debug build succeeded, the JVM unit test task reported `NO-SOURCE`, and the instrumented XML recorded 158 tests with zero failures, errors or skips. All 156 previous cases remain, with assertions updated for the intended presentation changes and two new cases added.

## Task 3 · Note editor and attachments

The editor opens on a Paper canvas with 20dp safe margins and a column up to 640dp wide. The New note or Edit note heading sits between 48dp navigation and delete targets above a thin Forest rule. Lucide arrow-left and trash-2 replace the old filled glyphs. Forest indicates navigation and Error indicates deletion. Both actions use the editorial ripple and a focus-only outline. The header scrolls with the document to preserve writing space in short windows.

The title uses 26sp IBM Plex Sans SemiBold. The body uses 16sp IBM Plex Sans Regular with extra space between lines. Hints identify the fields. A Forest cursor and underline mark the focused field. Opening a note leaves focus on the document until the user chooses a field. Long titles wrap within the page while keeping the original single-line IME flags. The body retains multiline input and grows from a 48dp minimum. Existing IDs and compatible view types preserve view restoration, selection, cursor position, validation and draft handling.

Location and Attachments follow the document in that order. The map-pin and a divider mark Location. An available address leads the section, with coordinates and accuracy below in supporting type. The privacy notice, provider feedback, pending Save, cancellation, retry, maps, removal and undo remain part of the existing state presentation. Attachments uses equally sized Camera and Gallery controls, end-aligned counts and a horizontally scrollable strip of 120 × 88dp previews. Text identifies pending upload, removal, unconfirmed upload and failure. Preview availability, ordering, recovery actions and the ten-photo limit still follow the existing attachment model. The same thumbnail targets open the immersive viewer.

The bottom bar has a thin Border rule, a Lucide microphone, a PT, EN or PL label with a Lucide chevron and the 6dp Forest primary Save note button. The active microphone uses a dot and a Listening accessibility label. The bar accounts for system bars, cutouts and the IME. The extra vertical margin is 4dp with the IME shown, giving wrapped attachment actions room to scroll into view in short landscape windows. Buttons and supporting labels can wrap without reducing target sizes or text size.

### Visual review

The captures use the real NoteEditActivity and existing test seams on the disposable API 35 emulator. A synthetic local session and generated fixtures allowed the Activity to follow its normal entry points offline. Portrait captures use the 1080 × 2400 default display at 420dpi. The large-type capture uses 840 × 1890 at the same density. The unchanged baseline APK was built from `937494d`. Copies of the initial baseline captures are also retained in the `baseline` folder.

Baseline and redesigned images use the same file names in `C:/Users/gomim/QuickNote-Reviews/editor-937494d-5584/baseline-verified` and `C:/Users/gomim/QuickNote-Reviews/editor-937494d-5584/verified-redesign`.

| State | PNG filename | Capture method |
| --- | --- | --- |
| New empty note | `01-new-empty.png` | Real editor opened as a new note. |
| Existing note | `02-existing-note.png` | Real editor opened on a synthetic, local-only Room row. |
| Resolved location | `03-resolved-location.png` | Real editor with a synthetic fix and a fake resolver returning a long address. |
| Coordinates with unavailable address | `04-address-unavailable.png` | Real editor with the same synthetic fix and a fake resolver returning no address. |
| Multiple attachments | `05-multiple-photos.png` | Real editor with three generated PNGs staged through the attachment model. |
| Failed preview | `06-preview-failure.png` | Real editor with an additional staged PNG header whose thumbnail cannot be decoded. |
| Active dictation | `07-active-dictation.png` | Real editor during a fake recognition attempt that sends no result or error. |
| Software keyboard | `08-keyboard-visible.png` | Real editor with the emulator’s software keyboard shown in the body field. |
| Landscape | `09-landscape.png` | Real editor rotated to landscape with the synthetic draft and attachments retained. |
| Narrow portrait, 200% font scale | `10-narrow-200-percent.png` | Real editor at a 320dp viewport and 200% font scale with a long title and body. |

At 200% in a 320dp portrait window, the title and body wrap fully and Save remains visible. The 640dp column avoids long lines in landscape. The resolved address leads the Location section, and the coordinate-only state keeps its retry and maps actions visible. The unavailable-preview and listening states have visible cues alongside their accessibility labels. The keyboard capture shows the writing focus and Save above the keyboard.

### Regression

Four `NoteEditorLayoutTest` cases cover field hints and heading semantics, writing focus, title reflow and selection after recreation, 200% support-section layout, and tapping Save with a real keyboard in portrait and landscape. Existing layout coverage now checks header targets, action wrapping, camera and gallery parity and readable attachment text. The viewer recreation case also checks the staged attachment’s visible pending label.

- The dictation selector formerly embedded a triangle in its label. The test now checks the same PT, EN or PL code, an end icon and the original full-language accessibility description. The active-recognition test also checks the Listening cue and its reset.
- The viewport case still checks the exact effective bottom inset and editorial padding, with 4dp of extra space in the keyboard state. The original safe area comes from the same combination of system bars, cutouts and IME. The retry check scrolls directly to the target and still requires the whole control to fit.
- The first regression isolated a short landscape viewport in which the large-type Retry upload action could not fully fit with the IME shown. The reduced IME margin resolved the measured case. A focused rerun passed both the 200% layout matrix and the live keyboard Save case.

Manual TalkBack traversal, API 24–25 rendering and physical-device camera, location and dictation are outside this run. The review uses fake location and dictation providers and synthetic attachments, including a failed preview. Upload and removal recovery are exercised in the instrumented regression.

### Verification result

On 14 December 2026, Android Studio’s Gradle runner completed `:app:assembleDebug :app:testDebugUnitTest :app:connectedDebugAndroidTest --console=plain`. The run used the isolated `QuickNote_Task5_1_API_35` template on `emulator-5584` with temporary data, snapshots disabled and no active default network. The JVM unit test task reported `NO-SOURCE`.

The connected XML in `app/build/outputs/androidTest-results/connected/debug/TEST-QuickNote_Task5_1_API_35(AVD) - 15-_app-.xml` records 162 tests in 220.423 seconds, with zero failures, errors or skips. This preserves the 158 baseline cases and adds four editor cases. The temporary capture fixture was removed before the final test build.

The disposable emulator was shut down and its temporary data directory was removed. The review PNGs remain in the directories above.

## Task 4 · Authentication

Login and registration reuse the dashboard document mark, 26sp Plex Sans wordmark and thin Forest rule. A single Paper column contains the heading, persistent labels associated with the 4dp outlined fields, a 6dp Forest submit button and understated account links. About remains available from Login. The column scrolls within the system bar, display cutout and keyboard insets, and actions can grow with the font size. Password masking and existing validation and loading behaviour are retained.

## Task 5 · Account and About

Account uses a flat Paper profile section, a persistent display-name label and Forest Save action. Email appears as plain profile information. About pairs the document mark and wordmark with ruled sections for project credits, authors, technologies and references. Both screens use scrollable Plex Sans layouts, 48dp Lucide back buttons, accessible headings and dark system bar icons. Account includes the keyboard inset in its scroll viewport. Sign out remains in the dashboard profile menu.

## Task 6 · Visual consistency

The dashboard account button pairs the Lucide user icon with the session display name. Long names are shortened visually, while the accessibility label retains the full name. The compact header keeps search beside the account action. The profile popup and editor dialogs use Plex Sans and the editorial palette, with Error reserved for confirming deletion and discard. The photo viewer keeps its black canvas and white controls. The launcher adapts the folded document mark into Forest legacy and adaptive icons, including round and themed variants. About credits the bundled font and icons and lists the location and paging libraries.

## Final implementation and verification

The six redesign commits through `77becbe` apply the editorial system to the dashboard, note editor, attachments and photo viewer, login and registration, Account and About. The existing XML and Material Components UI uses shared Paper and Forest colours, bundled IBM Plex Sans, Lucide controls and consistent focus and action states. The dashboard retains local search, cached notes and refresh feedback. The editor keeps draft, attachment, location and dictation workflows.

The dashboard reads the display name from the current session on return to the screen and after profile refresh. The account action displays the name beside the user icon, truncates long names visually and keeps the full accessible label. A blank name leaves the icon and the generic account label. The Forest launcher uses the folded document mark in default and round vectors for API 24–25, adaptive variants for API 26 and later, and a monochrome layer for supported themed launchers.

### Final Android regression

On 14 December 2026, the connected XML for `QuickNote_Regression_API_35` recorded **168 tests passed, with zero failures, errors or skips**. The suite duration in the XML was 229.801 seconds. The developer reported `BUILD SUCCESSFUL` in 4m 15s and the JVM unit test task reported `NO-SOURCE`. The previous `Medium_Phone_API_35` run failed 13 setup checks. The developer confirmed that all 13 passed on the dedicated clean emulator without code changes.

XML evidence is in `app/build/outputs/androidTest-results/connected/debug/TEST-QuickNote_Regression_API_35(AVD) - 15-_app-.xml`. The suite covers dashboard search and profile labels, auth and profile layouts, editor and viewer recreation, and rejection of stale location and dictation callbacks after session replacement.

### Completed manual visual review

The recorded API 35 reviews cover the baseline Login, Registration and About screens, the redesigned dashboard with synthetic notes, and the redesigned editor through its normal activity entry points with local fixtures. Dashboard checks included populated, empty, search, loading and failed refresh states, landscape and 200% font scale. Editor checks included new and existing notes, the keyboard, landscape, narrow 200% text, synthetic location, attachment previews and simulated dictation. The earlier capture sections record the viewports, fixture methods and file locations.

### Outstanding verification

- Traverse the redesigned screens, account menu and dialogs with TalkBack, including search status, list rows, editor focus and attachment controls.
- Verify API 24–25 rendering, including bundled font weights, system bars, focus and cursor styling, and legacy launcher icons. Check adaptive and themed launcher rendering on supported launchers.
- Physical-device location and dictation validation remains deferred. The visual review used a synthetic fix, a fake address resolver and a fake recogniser. Live acquisition, address lookup and speech recognition still need physical-device checks.
