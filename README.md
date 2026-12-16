# Hermes Text Editor

A clean, private, offline-focused text and Markdown editor for Android.

Hermes Text Editor is made for distraction-free writing: open a file, write comfortably, save safely, and return to your work whenever you need it.

## Features

- Create plain-text (`.txt`) and Markdown (`.md`) documents
- Open `.txt`, `.md`, and `.markdown` files with Android's system file picker
- Open `.pdf` and pictures (`.jpg`, `.png`, `.webp`, `.gif`, `.bmp`, `.heic`) in a read-only preview that draws the file itself: a PDF shows its real pages, a picture is shown as a picture, and the original file is never changed
- Open `.docx` and `.xlsx` in a read-only preview that keeps the formatting: headings, bold and italic runs, alignment, bullets and tables for Word, a cell grid with sheet tabs and column widths for Excel
- Recognize a document that arrives without a file extension (Telegram sends one as `application/octet-stream`) from its first bytes, instead of reading a PDF as text
- Open supported files directly from your Android file manager or other apps (such as Telegram); when an external app grants only temporary access, Hermes keeps an app-private copy while the file stays open or on Recent
- Save the current document normally, with clear save and error feedback
- Press and hold the floppy icon (bottom-right corner) to use:
  - **Save as…** — save a copy with a new filename, folder, or `.txt` / `.md` extension while preserving the exact original content
  - **Export as plain text…** — create a separate readable `.txt` copy of a Markdown document without Markdown symbols
- Automatic local draft recovery, per tab
- Up to ten open documents in a tab strip; each tab keeps its own unsaved draft, scroll position, Markdown preview mode and writing direction
- **Undo** and **Redo** using compact floating controls; history is local and bounded, and rapid typing is grouped into practical undo steps
- **Find in current document** with match highlighting, current/total result count, and previous/next navigation
- **Two-finger text zoom** in the editor and Markdown Preview, plus a **Font size** (`−` / `+`) stepper in the three-dot menu; your selected text size is stored locally
- Draggable **fast scrollbar** on the edge opposite the corner action buttons for quickly scrolling through long documents in Edit and Markdown Preview
- Markdown Preview for headings, tables, emphasis, lists, task lists, links, quotes, code blocks, and more
- Live styled Markdown source editing: Markdown symbols remain visible and editable while the source receives readable visual styling
- Long filenames stay on one tab line and can be swiped sideways to reveal the full name
- Light and Dark themes
- English and فارسی app interface
- Right-to-left (RTL) and left-to-right (LTR) writing controls
- A local direction suggestion when a clearly Persian or English document does not match the current writing direction
- First-run guide in English and فارسی, plus an in-app Help & Guide that can be replayed; it documents the tab strip and the session that comes back with it

## Markdown support

Existing Markdown files open in **Preview** mode for comfortable reading. Use the three-dot menu to switch between **Preview Markdown** and **Edit Markdown**.

Markdown source remains unchanged when you edit or save it. Source mode adds visual styling for common Markdown elements while keeping syntax visible and editable. New Markdown documents open in source-editing mode.

GitHub-style Markdown tables render in **Preview** with aligned columns, inline formatting, RTL support, and horizontal scrolling when a table is wider than the screen.

If you need a readable text-only copy, press and hold the floppy icon and choose **Export as plain text…**. Tables are formatted cleanly row by row, and the original Markdown file is not changed.

## Word, Excel, PDF, and pictures

Hermes opens modern Word (`.docx`), modern Excel (`.xlsx`), PDF files and pictures through the same Open button, the Recent page, or another app's **Open with** menu. Everything is read on the device; nothing is uploaded.

Each one opens the way it looks, not as extracted text:

- **PDF** — real pages, drawn one at a time as you scroll. Text stays selectable-looking and the page keeps its own layout, fonts and images. Files up to **200 MB** are parsed from disk instead of memory, so a big PDF does not exhaust the phone.
- **Word** — headings, bold/italic/underline runs, bullet lists, alignment and tables, laid out the way the document set them.
- **Excel** — a cell grid with the sheet tabs, numeric cells right-aligned, bold cells kept bold, and each sheet's own column widths.
- **Pictures** — JPEG, PNG, GIF, WebP, BMP, HEIC/HEIF shown as a preview at full width.

These tabs are **read-only**: their body is the document itself, not an editable buffer, and **Save** / **Save as…** / **Export** point at a new `.txt` or `.md` file so the original `.docx`, `.xlsx` or `.pdf` is never touched.

- There is **no OCR**: a scanned PDF or a photo of text is shown as a picture, not read as characters.
- Password-protected PDFs are not opened.
- Legacy binary formats (`.doc`, `.xls`, `.ppt`) are not supported.
- A document that exceeds the size or page limits is refused instead of risking the app being killed.

## Find, Undo, and Redo

Choose **Find** from the three-dot menu to search within the current document. Hermes highlights the active result, shows the current result and total number of matches, and provides previous/next navigation. Find never changes your document text.

The floating curved-arrow controls provide Undo and Redo while editing. They use a bounded history to avoid unlimited memory use. Undo and Redo change the current draft only; your saved file is not changed until you save.

## Text direction

Hermes can suggest the suitable writing direction when you open a clearly Persian or English document:

- Persian text can use Right-to-Left (RTL)
- English text can use Left-to-Right (LTR)

The suggestion appears only when the current writing direction does not match the document. You can always choose the direction yourself from the three-dot menu. Changing the app language does not translate your document.

## Privacy

Hermes Text Editor is designed to work offline.

- No ads
- No analytics
- No tracking
- No WebView
- No cloud sync
- No Internet permission

Your files remain on your device. The app accesses a file only when you choose it through Android's system file picker or share/open it from your file manager.

## Install

1. Open the [latest GitHub Release](https://github.com/sinach9995/Text-editor/releases/latest).
2. Download the signed release APK — not the debug APK.
3. Open the downloaded APK on your Android device and follow Android's installation steps.
4. If Google Play Protect recommends a scan for a newly published direct-download APK, choose **Scan app**.

> **Note:** GitHub APKs are installed directly rather than through Google Play. Android may show a scan recommendation for a newly published build. This does not change the app's offline/privacy design.

## Requirements

- Android 6.0 (API 23) or later

## The buttons

The five document actions sit in a column in the bottom-right corner, as line icons rather than words in a bar: **Save** (floppy), **New** (page with a plus), **Open** (folder), **Undo** and **Redo**, in that order from the top down. Each one is a 46dp dot, so the target is bigger than the 40dp square it replaced.

The column reacts to the keyboard. While the keyboard is open, New and Open are hidden and the remaining three (Save, Undo and Redo) lie down in a compact row along the bottom-right so they stay clear of the line you are typing.

## The header and the Recent page

The top of the screen is one band: the app icon, then the tabs, then a round menu button at the right end with the three dots stacked on it. There is no separate title bar any more, because it only repeated the name of the tab below it.

**Recent is a page behind the app icon, not a tab.** Tapping the icon opens it, and while it is open no tab in the strip is drawn as active -- the icon itself grows and takes a tinted plate, which is the only marker that you are not in a document. Tapping a tab, or New, leaves the page again.

The page opens with the app name over the word **Recent** and a rule across the width under them; everything below the rule is the list. New and Open sit under the rule, and beneath them every document open right now followed by the files this app has opened, newest first. A restored tab is listed too: a document you have open is recent by definition. Press and hold a closed entry on the list to forget it.

Grants matter here. A file opened from Recent is read through a permission this app was given when the file was first picked, so that permission is kept while a list entry still points at the file, and handed back when the entry is pushed off the end (the list keeps twelve) or the row turns out to be unreadable. When another app (such as Telegram) grants only temporary access that expires once both apps close, Hermes keeps an app-private copy so the tab and Recent entry continue working offline, and deletes that copy automatically once the file is no longer open or listed in Recent. Closing the last tab lands on Recent with an empty strip rather than leaving a blank document behind.

## Tabs

A strip in that band shows every open document. Tap a tab to switch to it; the dot before its name means it has unsaved changes, and **×** closes it. Closing a tab that has unsaved changes asks first.

The open tab is not a floating chip: it takes the colour of the page and is welded to the text below it by a curved foot that leaves the tab's side vertically, sweeps outwards and lands flat on the page edge. The foot is drawn per tab, so it travels with the tab while the strip scrolls. A long tab name can be dragged sideways to read the rest of it, and the row scrolls sideways once the tabs no longer fit.

Each tab keeps its own draft, undo history, scroll position, Markdown preview state and writing direction, so switching away and back returns you to the same place. A file that is already open is never opened twice: choosing it again switches to its tab instead.

Up to ten documents can stay open, and the app refuses new tabs once the combined text approaches its memory budget, rather than letting Android kill the app while you type.

## Current version

- **Version:** 1.9.2
- **Version code:** 21
- **Package:** `com.asoraksh.hermeseditor`

## Independent project notice

**Hermes Text Editor is an independent project by Sina Chaghamirza under AsoraKSH.**

It was created with assistance from the Hermes Agent AI and Notion AI as development tools. It is **not** built, maintained, endorsed, sponsored, or affiliated with any Hermes team, organization, company, or product. Use of those AI tools does not imply an official relationship or endorsement.

## Development

This repository contains the Android source code and GitHub Actions configuration used to build debug APKs and signed release APK/AAB files.

For security, signing keys, passwords, tokens, and GitHub Actions secret values are never stored in this repository.
