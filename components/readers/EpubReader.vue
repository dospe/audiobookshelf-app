<template>
  <div id="epub-frame" class="w-full">
    <div id="viewer" class="h-full w-full"></div>

    <div class="fixed left-0 h-8 w-full px-4 flex items-center" :class="isLightTheme ? 'bg-white text-black' : isDarkTheme ? 'bg-[#232323] text-white/80' : 'bg-black text-white/80'" :style="{ bottom: isPlayerOpen ? '120px' : '0px' }">
      <p v-if="totalLocations" class="text-xs text-slate-600">Location {{ currentLocationNum }} of {{ totalLocations }}</p>
      <div class="flex-grow" />
      <p class="text-xs">{{ progress }}%</p>
    </div>
  </div>
</template>

<script>
import ePub, { EpubCFI } from 'epubjs'
import TTSPlayer from '@/mixins/ttsPlayer'
import { AbsLogger } from '@/plugins/capacitor'

// Displays of a saved place before it counts as not reached (see displayTarget)
const DISPLAY_TARGET_ATTEMPTS = 3
// A page starting this close to the saved place (ratio of the book) still counts as reaching it
const DISPLAY_TARGET_TOLERANCE = 0.005
// Time for a displayed section to reflow once the theme is applied (see waitForLayout)
const DISPLAY_LAYOUT_SETTLE_MS = 100
// A precise saved place further than this (ratio of the book) from the saved ratio is stale - the ratio wins.
// Read aloud counts the ratio in paragraph text only, a few percent off the epub.js ratio of the same place.
const LOCATION_PROGRESS_MAX_MISMATCH = 0.05

export default {
  mixins: [TTSPlayer],
  props: {
    url: String,
    libraryItem: {
      type: Object,
      default: () => {}
    },
    isLocal: Boolean,
    keepProgress: Boolean,
    // The server copy of the progress could not be fetched when the book opened: server saves wait (see updateProgress)
    progressStale: Boolean
  },
  data() {
    return {
      /** @type {ePub.Book} */
      book: null,
      /** @type {ePub.Rendition} */
      rendition: null,
      progress: 0,
      totalLocations: 0,
      currentLocationNum: 0,
      currentLocationCfi: null,
      inittingDisplay: true,
      isRefreshingUI: false,
      // The last position not sent to the server while progressStale
      pendingServerProgress: null,
      // Set by goToLocation and the position slider: the relocations they cause are not saved
      suppressRelocationSave: false,
      // Start of the page the position slider turned to: that page is not saved (see relocated)
      previewCfi: null,
      // Target of the slider seek in progress (see refreshUI)
      seekingCfi: null,
      seekGeneration: 0,
      seekQueue: Promise.resolve(),
      // End of the displayed page as a ratio of the book, for the position slider
      displayedRatio: 0,
      // Ratio of the saved position the book could not be opened at: pages
      // behind it are not saved, so a failed resume does not overwrite it
      resumeGuardProgress: null,
      // In-flight generation of the cfi locations (see generateLocations)
      locationsPromise: null,
      // A page turned while the locations were generated, saved once they are complete
      relocationPendingSave: false,
      // Page start shown before a resize, turned to again once the resize is laid out (see refreshUI)
      resizeAnchorCfi: null,
      resizeSettling: false,
      resizeGeneration: 0,
      ttsSectionIndex: 0,
      ereaderSettings: {
        theme: 'dark',
        font: 'serif',
        fontScale: 100,
        lineSpacing: 115,
        textStroke: 0,
        ttsLanguage: 'en-US',
        ttsRate: 1
      }
    }
  },
  watch: {
    isPlayerOpen() {
      this.refreshUI()
    },
    progressStale(stale) {
      // The server can be written to again: the last position turned to meanwhile goes out
      if (!stale && this.pendingServerProgress) {
        const payload = this.pendingServerProgress
        this.pendingServerProgress = null
        this.sendServerProgress(payload)
      }
    }
  },
  computed: {
    /** @returns {string} */
    libraryItemId() {
      return this.libraryItem?.id
    },
    localLibraryItem() {
      if (this.isLocal) return this.libraryItem
      return this.libraryItem.localLibraryItem || null
    },
    localLibraryItemId() {
      return this.localLibraryItem?.id
    },
    serverLibraryItemId() {
      if (!this.isLocal) return this.libraryItem.id
      // Check if local library item is connected to the current server
      if (!this.libraryItem.serverAddress || !this.libraryItem.libraryItemId) return null
      if (this.$store.getters['user/getServerAddress'] === this.libraryItem.serverAddress) {
        return this.libraryItem.libraryItemId
      }
      return null
    },
    isPlayerOpen() {
      return this.$store.getters['getIsPlayerOpen']
    },
    readerHeightOffset() {
      return this.isPlayerOpen ? 204 : 104
    },
    /** @returns {Array<ePub.NavItem>} */
    chapters() {
      return this.book?.navigation?.toc || []
    },
    /** Position slider: per mille of the book, needs the cfi locations */
    seekState() {
      const ready = !this.inittingDisplay && !this.locationsPromise && this.totalLocations > 0
      // Opened, but the locations could not be generated: there is nothing to seek by
      if (!ready && !this.inittingDisplay && !this.locationsPromise) return null
      return { ready, min: 0, max: 1000, value: Math.round(this.displayedRatio * 1000) }
    },
    userItemProgress() {
      if (this.isLocal) return this.localItemProgress
      return this.serverItemProgress
    },
    localItemProgress() {
      return this.$store.getters['globals/getLocalMediaProgressById'](this.localLibraryItemId)
    },
    serverItemProgress() {
      return this.$store.getters['user/getUserMediaProgress'](this.serverLibraryItemId)
    },
    localStorageLocationsKey() {
      return `ebookLocations-${this.libraryItemId}`
    },
    /**
     * Saved reading position. Usually an epubcfi, but read aloud falls back to
     * the start of the spoken chapter when the extraction produced no cfi for
     * the paragraph, so a spine href is a valid saved location too.
     * @returns {string|null}
     */
    savedEbookLocation() {
      if (!this.keepProgress) return null
      if (!this.userItemProgress?.ebookLocation) return null
      return String(this.userItemProgress.ebookLocation)
    },
    /** @returns {number} saved position as a ratio of the whole book, 0 when there is none */
    savedEbookProgress() {
      if (!this.keepProgress) return 0
      const progress = Number(this.userItemProgress?.ebookProgress)
      if (isNaN(progress) || progress <= 0 || progress >= 1) return 0
      return progress
    },
    isLightTheme() {
      return this.ereaderSettings.theme === 'light'
    },
    isDarkTheme() {
      return this.ereaderSettings.theme === 'dark'
    },
    themeRules() {
      const isDark = this.ereaderSettings.theme === 'dark'
      const isBlack = this.ereaderSettings.theme === 'black'
      const fontColor = isDark ? '#fff' : isBlack ? '#fff' : '#000'
      const backgroundColor = isDark ? 'rgb(35 35 35)' : isBlack ? 'rgb(0 0 0)' : 'rgb(255, 255, 255)'

      return {
        '*': {
          color: `${fontColor}!important`,
          'background-color': `${backgroundColor}!important`,
          'line-height': this.ereaderSettings.lineSpacing + '%!important',
          '-webkit-text-stroke': this.ereaderSettings.textStroke / 100 + 'px ' + fontColor + '!important'
        },
        a: {
          color: `${fontColor}!important`
        }
      }
    }
  },
  methods: {
    /**
     * Apply the reader settings. The appearance goes to epub.js first: the
     * overrides are kept by the rendition and applied to every section it
     * renders, so they can be set before the book is displayed (the settings
     * arrive when the reader mounts, well before the first render). The read
     * aloud sync comes last and never throws, so it cannot leave the book at
     * the default font size as it once did.
     */
    updateSettings(settings) {
      const previousSettings = this.ereaderSettings
      this.ereaderSettings = settings

      if (this.rendition) {
        this.applyTheme()

        const fontScale = settings.fontScale || 100
        this.rendition.themes.fontSize(`${fontScale}%`)
        this.rendition.themes.font(settings.font)
        this.rendition.spread(settings.spread || 'auto')
      }

      this.ttsHandleSettingsChange(settings, previousSettings)
    },
    /**
     * Location of the displayed page, null while nothing is displayed yet.
     * epub.js throws on currentLocation() until the rendition has started
     * (its view manager exists only after the book opened).
     * @returns {Object|null}
     */
    displayedLocation() {
      if (!this.rendition?.manager) return null
      try {
        return this.rendition.currentLocation() || null
      } catch (error) {
        return null
      }
    },
    goToChapter(href) {
      // Chosen in the toc: saved from here on even when behind a failed resume
      this.resumeGuardProgress = null
      this.previewCfi = null
      return this.rendition?.display(href)
    },
    /**
     * Turn to a position saved elsewhere (another device, read aloud in the
     * car). The relocation it causes is not saved: the position came from the
     * server, and saving the start of the page it lands on here - a different
     * cfi with a different font size - would move the other device in turn.
     * @param {string} ebookLocation - cfi or spine href, may be empty
     * @param {number} ebookProgress - ratio of the whole book, 0 when unknown
     * @returns {Promise<boolean>} false when the position cannot be resolved
     */
    async goToLocation(ebookLocation, ebookProgress) {
      if (!this.rendition || !this.book) return false
      const location = ebookLocation || null
      const progress = Number(ebookProgress) || 0
      this.logResume(`goToLocation: ${location || 'no cfi'} at ${this.formatRatio(progress)}, from ${this.describeDisplayedLocation()}, locations ${this.book.locations.length()}`)
      if (this.locationsNeededFor(location, progress)) await this.generateLocations()
      const target = this.resolveDisplayTarget(location, progress)
      if (!target) {
        this.logResume('goToLocation: the place resolves to no target')
        return false
      }
      // A slider seek still waiting would turn away again
      this.seekGeneration++
      this.previewCfi = null
      const reached = await this.displayWithoutSaving(target)
      this.logResume(`goToLocation: target ${target} ${reached ? 'reached' : 'NOT reached'}, displayed ${this.describeDisplayedLocation()}`)
      if (!reached) return false
      this.resumeGuardProgress = null
      return true
    },
    /**
     * @param {string} target - cfi or spine href
     * @returns {Promise<boolean>} whether the displayed page shows the target
     */
    async displayWithoutSaving(target) {
      this.suppressRelocationSave = true
      this.currentLocationCfi = target
      let reached = false
      try {
        reached = await this.displayTarget(target)
      } catch (error) {
        console.error(`[EpubReader] Failed to display ${target}`, error)
      }
      this.suppressRelocationSave = false
      this.currentLocationCfi = this.displayedLocation()?.start?.cfi || this.currentLocationCfi
      this.updateDisplayedProgress()
      return reached
    },
    /**
     * @param {number} value - per mille of the book
     * @returns {string|null} cfi or spine href at the slider value
     */
    seekTarget(value) {
      if (value <= 0) return this.book.spine.spineItems.find((section) => section.href && section.linear !== false)?.href || null
      return this.cfiFromRatio(Math.min(value / 1000, 0.9999))
    },
    seekLabel(value) {
      if (!this.seekState?.ready) return this.$strings.MessageEbookPositionPreparing
      const percent = `${Math.round(value / 10)}%`
      const title = this.chapterTitleAt(this.seekTarget(value))
      return title ? `${percent} · ${title}` : percent
    },
    /**
     * @param {string|null} target - cfi or spine href
     * @returns {string} title of the toc entry the target belongs to, empty when unknown
     */
    chapterTitleAt(target) {
      const section = target ? this.getSpineSection(target) : null
      if (!section) return ''
      // The first toc entry of each spine section
      const titles = new Map()
      const addTocItems = (items) => {
        for (const item of items || []) {
          const href = (item.href || '').split('#')[0]
          const itemSection = href ? this.getSpineSection(href) : null
          if (itemSection && !titles.has(itemSection.index)) titles.set(itemSection.index, item.label?.trim() || '')
          addTocItems(item.subitems)
        }
      }
      addTocItems(this.chapters)
      for (let index = section.index; index >= 0; index--) {
        if (titles.has(index)) return titles.get(index)
      }
      return ''
    },
    /**
     * Position slider: show a place without saving it. It is saved once a page
     * is turned from there.
     * @param {number} value - per mille of the book
     */
    seekTo(value) {
      const generation = ++this.seekGeneration
      // One at a time: displayTarget insists on its place and would fight a newer seek
      this.seekQueue = this.seekQueue.then(async () => {
        if (generation !== this.seekGeneration || !this.rendition) return
        const target = this.seekTarget(value)
        if (!target) return
        // Chosen by the user: saved from here on even when behind a failed resume
        this.resumeGuardProgress = null
        this.previewCfi = null
        this.seekingCfi = target
        // Turning back after a resize still in progress turns here instead
        if (this.resizeSettling) {
          this.resizeAnchorCfi = target
          this.resizeGeneration++
        }
        await this.displayWithoutSaving(target)
        // The page shown, not the target: that is what the next turn leaves
        this.previewCfi = this.displayedLocation()?.start?.cfi || null
        this.seekingCfi = null
      })
      // A failed seek must not hold up the ones after it
      this.seekQueue = this.seekQueue.catch((error) => {
        this.seekingCfi = null
        console.error('[EpubReader] Failed to seek', error)
      })
      return this.seekQueue
    },
    /**
     * @param {string} cfi
     * @param {Object} location - displayed location
     * @returns {boolean} whether the page of the location holds the cfi
     */
    isOnPage(cfi, location) {
      try {
        const cfiCompare = new EpubCFI()
        const fromStart = cfiCompare.compare(cfi, location.start.cfi)
        return fromStart === 0 || (fromStart > 0 && cfiCompare.compare(cfi, location.end.cfi) < 0)
      } catch (error) {
        return false
      }
    },
    /**
     * Display a target and check the page shows it. epub.js lands short of a
     * place deep in a long section while the section is still being laid
     * out (the section start, or pages before the place); displaying it
     * again once the layout is done gets there.
     * @param {string} target - cfi or spine href
     * @returns {Promise<boolean>} whether the displayed page shows the target
     */
    async displayTarget(target) {
      for (let attempt = 1; attempt <= DISPLAY_TARGET_ATTEMPTS; attempt++) {
        await this.rendition.display(target)
        await this.waitForLayout()
        if (this.isDisplayingTarget(target, 0)) return true
        console.warn(`[EpubReader] Landed away from ${target} (attempt ${attempt})`)
      }
      return this.isDisplayingTarget(target, DISPLAY_TARGET_TOLERANCE)
    },
    /**
     * Wait until the displayed section is laid out: the theme applied when a
     * section renders reflows it after the display resolved, moving the page,
     * and the relocation is reported a frame later
     */
    waitForLayout() {
      return new Promise((resolve) => requestAnimationFrame(() => requestAnimationFrame(() => setTimeout(resolve, DISPLAY_LAYOUT_SETTLE_MS))))
    },
    /**
     * Whether the displayed page shows a display target: the page holds the
     * cfi, or starts within the tolerance from it. A chapter target (spine
     * href, chapter cfi) is shown by any page of the chapter.
     * @param {string} target - cfi or spine href
     * @param {number} tolerance - ratio of the book the page start may be off
     * @returns {boolean}
     */
    isDisplayingTarget(target, tolerance) {
      const location = this.displayedLocation()
      if (!location?.start?.cfi || !location?.end?.cfi) return false
      if (this.isChapterGranularityLocation(target)) {
        const section = this.getSpineSection(target)
        return !section || section.index === location.start.index
      }
      try {
        const cfiCompare = new EpubCFI()
        if (cfiCompare.compare(target, location.start.cfi) >= 0 && cfiCompare.compare(target, location.end.cfi) <= 0) return true
      } catch (error) {
        return false
      }
      if (!tolerance || !this.hasLocations()) return false
      const targetPercentage = this.book.locations.percentageFromCfi(target)
      return typeof targetPercentage === 'number' && Math.abs(targetPercentage - (location.start.percentage || 0)) <= tolerance
    },
    /** The percentage in the footer from the displayed page, once the locations can tell it */
    updateDisplayedProgress() {
      const location = this.displayedLocation()
      if (typeof location?.end?.percentage === 'number') this.displayedRatio = location.end.percentage
      if (!location?.end?.percentage) return
      this.progress = Math.round(location.end.percentage * 100)
      this.currentLocationNum = location.start.location || 0
    },
    /**
     * Whether a saved position lies on the displayed page
     * @param {string} ebookLocation
     * @param {number} ebookProgress
     * @returns {boolean}
     */
    isAtLocation(ebookLocation, ebookProgress) {
      const location = this.displayedLocation()
      if (!location?.start?.cfi || !location?.end?.cfi) return false
      const target = this.resolveDisplayTarget(ebookLocation || null, Number(ebookProgress) || 0)
      if (!target || !target.startsWith('epubcfi')) return false
      try {
        const cfiCompare = new EpubCFI()
        return cfiCompare.compare(target, location.start.cfi) >= 0 && cfiCompare.compare(target, location.end.cfi) < 0
      } catch (error) {
        return false
      }
    },
    /** A position turned to while the server progress was stale is not sent after all (the server had a newer one) */
    discardPendingProgress() {
      this.pendingServerProgress = null
    },
    /**
     * TTS hook: paragraphs of the section at the current reading location.
     * Paragraph `ref` is the epub cfi of the element, used to follow along.
     */
    ttsCollectParagraphs() {
      const location = this.displayedLocation()
      if (!location?.start) return []
      this.ttsSectionIndex = location.start.index
      return this.ttsCollectSectionParagraphs()
    },
    /** TTS hook: start from the first paragraph on the currently visible page */
    ttsStartIndex(paragraphs) {
      const location = this.displayedLocation()
      if (!location?.start?.cfi) return 0
      const cfiCompare = new EpubCFI()
      const startIndex = paragraphs.findIndex((p) => {
        try {
          return p.ref && cfiCompare.compare(p.ref, location.start.cfi) >= 0
        } catch (error) {
          return false
        }
      })
      return startIndex < 0 ? paragraphs.length - 1 : startIndex
    },
    /** TTS hook: display the next spine section, skipping ones with no readable text */
    async ttsAdvanceUnit() {
      let nextSection = this.book.spine.get(this.ttsSectionIndex + 1)
      while (nextSection) {
        this.ttsSectionIndex = nextSection.index
        const session = this.ttsSessionId
        await this.rendition.display(nextSection.href).catch((error) => {
          console.error('[EpubReader] TTS failed to display section', error)
        })
        if (session !== this.ttsSessionId) return null

        const paragraphs = this.ttsCollectSectionParagraphs()
        if (paragraphs.length) return paragraphs
        nextSection = this.book.spine.get(this.ttsSectionIndex + 1)
      }
      return null
    },
    /** TTS hook: turn the page when the spoken paragraph is not on the visible page */
    ttsFollowParagraph(paragraph) {
      const cfi = paragraph.ref
      if (!cfi) return
      const location = this.displayedLocation()
      if (!location?.start?.cfi || !location?.end?.cfi) return
      try {
        const cfiCompare = new EpubCFI()
        if (cfiCompare.compare(cfi, location.end.cfi) >= 0 || cfiCompare.compare(cfi, location.start.cfi) < 0) {
          this.rendition.display(cfi).catch((error) => {
            console.error('[EpubReader] TTS failed to follow location', error)
          })
        }
      } catch (error) {
        console.error('[EpubReader] TTS failed to compare locations', error)
      }
    },
    /** @returns {Array<{ text: string, ref: string }>} paragraphs with their cfi as ref */
    ttsCollectSectionParagraphs() {
      const contents = this.getTTSSectionContents()
      if (!contents) return []
      return this.ttsCollectHtmlParagraphs(contents.document?.body).map((p) => {
        let cfi = null
        try {
          cfi = contents.cfiFromNode(p.ref)
        } catch (error) {
          console.error('[EpubReader] TTS failed to get cfi for element', error)
        }
        return { text: p.text, ref: cfi }
      })
    },
    getTTSSectionContents() {
      const contents = this.rendition?.getContents() || []
      return contents.find((c) => c.sectionIndex === this.ttsSectionIndex) || contents[0] || null
    },
    /**
     * Native TTS hook: extract the whole book by walking the spine without
     * rendering. Paragraph location is the epub cfi of the element.
     */
    async ttsExtractBook() {
      if (!this.book?.spine) return null

      // Map spine hrefs to chapter titles from the toc
      const tocTitles = {}
      const addTocItems = (items) => {
        for (const item of items || []) {
          const href = (item.href || '').split('#')[0]
          if (href && !tocTitles[href]) tocTitles[href] = item.label?.trim() || ''
          addTocItems(item.subitems)
        }
      }
      addTocItems(this.chapters)

      const chapters = []
      for (const section of this.book.spine.spineItems || []) {
        if (section.linear === false || section.linear === 'no') continue
        try {
          const doc = await section.load(this.book.load.bind(this.book))
          const body = doc?.querySelector?.('body') || doc?.getElementsByTagName?.('body')?.[0] || doc
          const paragraphs = this.ttsCollectHtmlParagraphs(body).map((p) => {
            let cfi = null
            try {
              cfi = new EpubCFI(p.ref, section.cfiBase).toString()
            } catch (error) {
              // paragraph stays speakable without follow-along
            }
            return { text: p.text, location: cfi, chars: p.text.length }
          })
          section.unload()
          if (!paragraphs.length) continue
          chapters.push({
            title: tocTitles[(section.href || '').split('#')[0]] || '',
            startLocation: section.href || '',
            // Fallback saved position for paragraphs whose cfi could not be built
            startCfi: section.cfiBase ? `epubcfi(${section.cfiBase}!/4)` : null,
            paragraphs
          })
        } catch (error) {
          console.error('[EpubReader] ttsExtractBook failed to load section', section.href, error)
        }
      }
      return { ebookFormat: 'epub', chapters }
    },
    /** Native TTS hook: the language the epub declares (dc:language), null when none */
    ttsEbookLanguage() {
      return this.book?.packaging?.metadata?.language || null
    },
    /** Native TTS hook: start at the chapter/paragraph of the visible page */
    ttsNativeStartPosition(book) {
      const location = this.displayedLocation()
      const currentHref = this.book?.spine?.get(location?.start?.index)?.href
      const chapterIndex = book.chapters.findIndex((c) => c.startLocation === currentHref)
      if (chapterIndex < 0) return { chapterIndex: 0, paragraphIndex: 0 }

      const cfiCompare = new EpubCFI()
      let paragraphIndex = book.chapters[chapterIndex].paragraphs.findIndex((p) => {
        try {
          return p.location && cfiCompare.compare(p.location, location.start.cfi) >= 0
        } catch (error) {
          return false
        }
      })
      if (paragraphIndex < 0) paragraphIndex = 0
      return { chapterIndex, paragraphIndex }
    },
    /** Native TTS hook: follow the spoken paragraph while the reader is open */
    ttsNativeFollow(event) {
      if (event.location) this.ttsFollowParagraph({ ref: event.location })
    },
    /** TTS hook: whether the paragraph (an epub cfi) is on the visible page, null while nothing is displayed */
    ttsIsParagraphVisible(paragraph) {
      const cfi = paragraph.ref || paragraph.location
      const location = this.displayedLocation()
      if (!cfi || !location?.start?.cfi || !location?.end?.cfi) return null
      try {
        const cfiCompare = new EpubCFI()
        return cfiCompare.compare(cfi, location.start.cfi) >= 0 && cfiCompare.compare(cfi, location.end.cfi) < 0
      } catch (error) {
        return null
      }
    },
    /**
     * TTS hook: characters on the visible page, from the generated cfi
     * locations (100 characters each). 0 when the locations are not ready or
     * nothing is displayed yet (the settings are applied before the first
     * render - asking epub.js for the location then used to throw and abort
     * the appearance settings with it).
     */
    ttsEstimatePageChars() {
      const location = this.displayedLocation()
      const startLocation = location?.start?.location
      const endLocation = location?.end?.location
      if (!this.totalLocations || !(startLocation >= 0) || !(endLocation >= startLocation)) return 0
      return (endLocation - startLocation + 1) * 100
    },
    /** TTS hook: turn pages for the rewind/forward buttons */
    async ttsTurnPages(delta) {
      if (!this.rendition) return
      const pages = Math.abs(delta)
      for (let i = 0; i < pages; i++) {
        // Both resolve once the new page is displayed; at the ends of the book they are no-ops
        if (delta < 0) await this.rendition.prev()
        else await this.rendition.next()
      }
    },
    prev() {
      if (this.rendition) {
        this.rendition.prev()
      }
    },
    next() {
      if (this.rendition) {
        this.rendition.next()
      }
    },
    /**
     * @param {object} payload
     * @param {string} payload.ebookLocation - CFI of the current location
     * @param {string} payload.ebookProgress - eBook Progress Percentage
     */
    async updateProgress(payload) {
      if (!this.keepProgress) return

      // Update local item
      if (this.localLibraryItemId) {
        const localPayload = {
          localLibraryItemId: this.localLibraryItemId,
          ...payload
        }
        const localResponse = await this.$db.updateLocalEbookProgress(localPayload)
        if (localResponse.localMediaProgress) {
          this.$store.commit('globals/updateLocalMediaProgress', localResponse.localMediaProgress)
        }
      }

      // Update server item
      if (this.serverLibraryItemId) {
        if (this.progressStale) {
          // The server may hold a position another device wrote after the copy
          // this book opened from - kept back until the server answers or the
          // grace period ends (see Reader.refreshItemProgress)
          this.pendingServerProgress = payload
          return
        }
        this.sendServerProgress(payload)
      }
    },
    sendServerProgress(payload) {
      if (!this.serverLibraryItemId) return
      this.$emit('progress-saved', payload)
      this.$nativeHttp.patch(`/api/me/progress/${this.serverLibraryItemId}`, payload).catch((error) => {
        console.error('EpubReader.updateProgress failed:', error)
      })
    },
    getAllEbookLocationData() {
      const locations = []
      let totalSize = 0 // Total in bytes

      for (const key in localStorage) {
        if (!localStorage.hasOwnProperty(key) || !key.startsWith('ebookLocations-')) {
          continue
        }

        try {
          const ebookLocations = JSON.parse(localStorage[key])
          if (!ebookLocations.locations) throw new Error('Invalid locations object')

          ebookLocations.key = key
          ebookLocations.size = (localStorage[key].length + key.length) * 2
          locations.push(ebookLocations)
          totalSize += ebookLocations.size
        } catch (error) {
          console.error('Failed to parse ebook locations', key, error)
          localStorage.removeItem(key)
        }
      }

      // Sort by oldest lastAccessed first
      locations.sort((a, b) => a.lastAccessed - b.lastAccessed)

      return {
        locations,
        totalSize
      }
    },
    /** @param {string} locationString */
    checkSaveLocations(locationString) {
      const maxSizeInBytes = 3000000 // Allow epub locations to take up to 3MB of space
      const newLocationsSize = JSON.stringify({ lastAccessed: Date.now(), locations: locationString }).length * 2

      // Too large overall
      if (newLocationsSize > maxSizeInBytes) {
        console.error('Epub locations are too large to store. Size =', newLocationsSize)
        return
      }

      const ebookLocationsData = this.getAllEbookLocationData()

      let availableSpace = maxSizeInBytes - ebookLocationsData.totalSize

      // Remove epub locations until there is room for locations
      while (availableSpace < newLocationsSize && ebookLocationsData.locations.length) {
        const oldestLocation = ebookLocationsData.locations.shift()
        console.log(`Removing cached locations for epub "${oldestLocation.key}" taking up ${oldestLocation.size} bytes`)
        availableSpace += oldestLocation.size
        localStorage.removeItem(oldestLocation.key)
      }

      console.log(`Cacheing epub locations with key "${this.localStorageLocationsKey}" taking up ${newLocationsSize} bytes`)
      this.saveLocations(locationString)
    },
    /** @param {string} locationString */
    saveLocations(locationString) {
      localStorage.setItem(
        this.localStorageLocationsKey,
        JSON.stringify({
          lastAccessed: Date.now(),
          locations: locationString
        })
      )
    },
    loadLocations() {
      const locationsObjString = localStorage.getItem(this.localStorageLocationsKey)
      if (!locationsObjString) return null

      const locationsObject = JSON.parse(locationsObjString)

      // Remove invalid location objects
      if (!locationsObject.locations) {
        console.error('Invalid epub locations stored', this.localStorageLocationsKey)
        localStorage.removeItem(this.localStorageLocationsKey)
        return null
      }

      // Update lastAccessed
      this.saveLocations(locationsObject.locations)

      return locationsObject.locations
    },
    /**
     * Generate the cfi locations used by the location counter and by progress
     * based resume. A generation already running is waited for, not repeated.
     */
    generateLocations() {
      if (this.locationsPromise) return this.locationsPromise
      const book = this.book
      this.locationsPromise = book.locations
        .generate(100)
        .then(() => {
          if (book !== this.book) return
          this.totalLocations = book.locations.length()
          this.checkSaveLocations(book.locations.save())
        })
        .catch((error) => {
          console.error('[EpubReader] Failed to generate locations', error)
        })
        .finally(() => {
          if (book !== this.book) return
          this.locationsPromise = null
          this.updateDisplayedProgress()
          if (this.relocationPendingSave && !this.inittingDisplay) {
            // The page turned to meanwhile, with its percentage from the complete locations
            this.relocationPendingSave = false
            const location = this.displayedLocation()
            this.currentLocationCfi = null
            if (location?.start?.cfi) this.relocated(location)
          }
        })
      return this.locationsPromise
    },
    /**
     * Whether the cfi locations are complete. epub.js fills them while it
     * generates them, a partial set maps a ratio to a place far too early.
     * @returns {boolean}
     */
    hasLocations() {
      return !this.locationsPromise && !!this.book?.locations?.length()
    },
    /**
     * Whether resolving a saved position needs the cfi locations, which are
     * not there yet: whenever the position has a character ratio. It maps the
     * ratio to a place when the position is the ratio alone or refines a
     * chapter (read aloud without paragraph cfis - Android Auto), and tells a
     * stale cfi saved along with a newer ratio (see resolveDisplayTarget).
     * @param {string|null} location - cfi or spine href
     * @param {number} progress - ratio of the whole book, 0 when unknown
     * @returns {boolean}
     */
    locationsNeededFor(location, progress) {
      return Number(progress) > 0 && Number(progress) < 1 && !this.hasLocations()
    },
    /**
     * Spine section a saved location points into, null when it resolves to none
     * @param {string} location - cfi or spine href
     * @returns {ePub.Section|null}
     */
    getSpineSection(location) {
      try {
        return this.book.spine.get(location) || null
      } catch (error) {
        console.error(`[EpubReader] Invalid saved location ${location}`, error)
        return null
      }
    },
    /** @returns {string|null} cfi for the saved character ratio, needs the locations generated */
    cfiFromSavedProgress() {
      return this.cfiFromRatio(this.savedEbookProgress)
    },
    /**
     * @param {number} ratio - position as a ratio of the whole book
     * @returns {string|null} cfi at the ratio, null outside (0, 1) or while the locations are not generated
     */
    cfiFromRatio(ratio) {
      const progress = Number(ratio)
      if (!(progress > 0) || progress >= 1 || !this.hasLocations()) return null
      try {
        // epubjs answers with -1 when the ratio maps outside the locations
        const cfi = this.book.locations.cfiFromPercentage(progress)
        return typeof cfi === 'string' && cfi.startsWith('epubcfi') ? cfi : null
      } catch (error) {
        console.error('[EpubReader] Failed to map the progress ratio to a cfi', error)
        return null
      }
    },
    /**
     * A spine href or a cfi with no path inside the section only locates the
     * chapter, not the position in it - read aloud saves those when the
     * extraction produced no paragraph cfis
     * @param {string} location
     */
    isChapterGranularityLocation(location) {
      if (!location.startsWith('epubcfi')) return true
      try {
        const cfi = new EpubCFI(location)
        // A range (what the locations map a ratio to) is a place, its path is only the common parent
        if (cfi.range) return false
        return (cfi.path?.steps?.length || 0) <= 1
      } catch (error) {
        return false
      }
    },
    /**
     * Where to open the book, most precise saved position first:
     * 1. the cfi saved by the reader or by read aloud following paragraph cfis
     * 2. the chapter saved by read aloud without paragraph cfis, refined with
     *    the character ratio when that lands in the same chapter
     * 3. the character ratio on its own
     * @returns {string|null} cfi or spine href to display, null to start at the beginning
     */
    getDisplayTarget() {
      return this.resolveDisplayTarget(this.savedEbookLocation, this.savedEbookProgress)
    },
    /**
     * Where a read aloud session of this book that is still running or paused
     * in the background is right now: the spoken paragraph cfi (reader
     * extraction), the chapter refined with the spoken character ratio (native
     * extraction has no paragraph cfis) or the ratio alone. The saved progress
     * can lag behind the engine while the WebView was not running, so this
     * comes first when a session exists.
     * @param {object|null} session - ttsNativeSessionState payload
     * @returns {string|null} cfi or spine href to display
     */
    getSessionDisplayTarget(session) {
      if (!session) return null
      const location = session.location ? String(session.location) : null
      const progress = Number(session.progress)
      return this.resolveDisplayTarget(location, progress > 0 && progress < 1 ? progress : 0)
    },
    /**
     * @param {string|null} savedLocation - cfi or spine href
     * @param {number} savedProgress - ratio of the whole book, 0 when unknown
     * @returns {string|null} cfi or spine href to display, null to start at the beginning
     */
    resolveDisplayTarget(savedLocation, savedProgress) {
      // A library item can hold ebook files of several formats sharing one
      // progress - a page number saved by the pdf reader is no spine target
      const isEpubLocation = savedLocation && (savedLocation.startsWith('epubcfi') || isNaN(savedLocation))
      const section = isEpubLocation ? this.getSpineSection(savedLocation) : null
      if (!section) return this.cfiFromRatio(savedProgress)
      if (!this.isChapterGranularityLocation(savedLocation)) {
        // A cfi and a ratio saved together describe the same place. When they
        // disagree the cfi was left over from an earlier save that did not
        // carry one (the ratio moved on without it) - the ratio is the place.
        const locationPercentage = this.percentageOfLocation(savedLocation)
        if (locationPercentage !== null && savedProgress > 0 && Math.abs(locationPercentage - savedProgress) > LOCATION_PROGRESS_MAX_MISMATCH) {
          const progressCfi = this.cfiFromRatio(savedProgress)
          if (progressCfi) {
            this.logResume(`Saved cfi ${savedLocation} is at ${this.formatRatio(locationPercentage)}, the saved ratio is ${this.formatRatio(savedProgress)} - using the ratio`)
            return progressCfi
          }
        }
        return savedLocation
      }

      const progressCfi = this.cfiFromRatio(savedProgress)
      if (progressCfi && this.getSpineSection(progressCfi)?.index === section.index) return progressCfi
      return savedLocation
    },
    /**
     * @param {string} location - cfi
     * @returns {number|null} ratio of the book at the cfi, null while the locations are not complete
     */
    percentageOfLocation(location) {
      if (!this.hasLocations()) return null
      try {
        const percentage = this.book.locations.percentageFromCfi(location)
        return typeof percentage === 'number' && !isNaN(percentage) ? percentage : null
      } catch (error) {
        return null
      }
    },
    /** @param {number} ratio */
    formatRatio(ratio) {
      return `${(Number(ratio) * 100).toFixed(1)}%`
    },
    /** Where the displayed page is, for the resume log */
    describeDisplayedLocation() {
      const location = this.displayedLocation()
      if (!location?.start) return 'nothing displayed'
      return `${location.start.cfi} (location ${location.start.location} of ${this.book?.locations?.length() || 0}, ${this.formatRatio(location.start.percentage || 0)})`
    },
    /**
     * Resume and jump diagnostics, kept in the app log (Settings - Logs) so a
     * place the reader failed to open can be told apart from a wrong saved place
     * @param {string} message
     */
    logResume(message) {
      console.log(`[EpubReader] ${message}`)
      AbsLogger.info({ tag: 'EpubReader', message }).catch(() => {})
    },
    /** @param {string} location - CFI of the new location */
    relocated(location) {
      console.log(`[EpubReader] relocated ${location.start.cfi}`)
      if (this.inittingDisplay) {
        console.log(`[EpubReader] relocated but initting display ${location.start.cfi}`)
        return
      }
      this.currentLocationNum = location.start.location
      if (typeof location.end.percentage === 'number') this.displayedRatio = location.end.percentage

      if (this.suppressRelocationSave) {
        // Landed on a position from the server (goToLocation) - shown, not saved back
        console.log(`[EpubReader] Displayed the position saved elsewhere ${location.start.cfi}`)
        this.currentLocationCfi = location.start.cfi
        if (location.end.percentage) this.progress = Math.round(location.end.percentage * 100)
        return
      }

      if (this.currentLocationCfi === location.start.cfi) {
        console.log(`[EpubReader] location already saved`, location.start.cfi)
        return
      }

      if (this.previewCfi) {
        if (this.isOnPage(this.previewCfi, location)) {
          // Still the page the slider turned to, laid out again - no page turned yet
          this.currentLocationCfi = location.start.cfi
          if (location.end.percentage) this.progress = Math.round(location.end.percentage * 100)
          return
        }
        this.previewCfi = null
      }

      if (this.locationsPromise) {
        // The percentage of a partial set of locations is wrong - saved once they are complete (see generateLocations)
        this.currentLocationCfi = location.start.cfi
        this.relocationPendingSave = true
        return
      }

      if (this.resumeGuardProgress !== null) {
        const percentage = location.end.percentage || 0
        if (!percentage || percentage < this.resumeGuardProgress - 0.01) {
          // The saved position could not be opened - a page before it is not saved over it
          console.log(`[EpubReader] Not saving ${location.start.cfi}, behind the saved position that failed to open`)
          this.currentLocationCfi = location.start.cfi
          if (percentage) this.progress = Math.round(percentage * 100)
          return
        }
        this.resumeGuardProgress = null
      }

      console.log(`[EpubReader] Saving new location ${location.start.cfi}`)
      this.currentLocationCfi = location.start.cfi

      if (location.end.percentage) {
        this.updateProgress({
          ebookLocation: location.start.cfi,
          ebookProgress: location.end.percentage
        })
        this.progress = Math.round(location.end.percentage * 100)
      } else {
        this.updateProgress({
          ebookLocation: location.start.cfi
        })
      }
    },
    initEpub() {
      this.progress = Math.round((this.userItemProgress?.ebookProgress || 0) * 100)

      /** @type {EpubReader} */
      const reader = this

      // Use axios to make request because we have token refresh logic in interceptor
      const customRequest = async (url) => {
        try {
          return this.$axios.$get(url, {
            responseType: 'arraybuffer'
          })
        } catch (error) {
          console.error('EpubReader.initEpub customRequest failed:', error)
          throw error
        }
      }

      console.log('[EpubReader] initEpub', reader.url)
      /** @type {ePub.Book} */
      reader.book = new ePub(reader.url, {
        width: window.innerWidth,
        height: window.innerHeight - this.readerHeightOffset,
        openAs: 'epub',
        requestMethod: this.isLocal ? null : customRequest
      })

      /** @type {ePub.Rendition} */
      reader.rendition = reader.book.renderTo('viewer', {
        width: window.innerWidth,
        height: window.innerHeight - this.readerHeightOffset,
        snap: true,
        manager: 'continuous',
        flow: 'paginated'
      })

      reader.book.ready.then(async () => {
        console.log('%c [EpubReader] Book ready', 'color:cyan;')
        // The language of the book (dc:language) is a read aloud language default
        this.$emit('loaded', { chapters: this.chapters, language: reader.book.packaging?.metadata?.language || null })

        // Load the cached cfi locations first - resuming from a saved
        // character ratio needs them
        const savedLocations = this.loadLocations()
        if (savedLocations) {
          reader.book.locations.load(savedLocations)
          this.totalLocations = reader.book.locations.length()
        }

        // A read aloud session of this book still running or paused in the
        // background is the most current position - the saved progress in the
        // store lags behind it while the WebView was not running
        const ttsSession = await this.ttsNativeSessionState
        this.logResume(
          `Opening ${this.libraryItemId}: saved ${this.savedEbookLocation || 'no cfi'} at ${this.formatRatio(this.savedEbookProgress)} (keepProgress ${this.keepProgress}, local ${this.isLocal}), cached locations ${reader.book.locations.length()}` +
            (ttsSession ? `, read aloud session ${ttsSession.state} at ${ttsSession.location || 'no cfi'} ${this.formatRatio(ttsSession.progress || 0)}` : '')
        )
        const sessionProgress = Number(ttsSession?.progress) > 0 && Number(ttsSession?.progress) < 1 ? Number(ttsSession.progress) : 0
        if ((ttsSession && this.locationsNeededFor(ttsSession.location ? String(ttsSession.location) : null, sessionProgress)) || this.locationsNeededFor(this.savedEbookLocation, this.savedEbookProgress)) {
          // The position is the character ratio, maybe refining a chapter
          // (read aloud extraction without cfis, Android Auto) - generating
          // the locations maps it to a place, worth the wait to not restart
          // the book or the chapter
          await this.generateLocations()
        }
        let displayCfi = this.getSessionDisplayTarget(ttsSession) || this.getDisplayTarget()
        const resumeProgress = displayCfi ? sessionProgress || this.savedEbookProgress : 0
        // Some epubs have spine entries referencing missing manifest items
        // (e.g. a dangling cover page). Displaying those fails and leaves the
        // reader blank - start at the first spine item that actually resolves.
        if (!displayCfi) {
          const firstValidSection = reader.book.spine.spineItems.find((section) => section.href && section.linear !== false)
          if (firstValidSection) displayCfi = firstValidSection.href
        }

        reader.rendition.on('displayed', async () => {
          console.log('%c [EpubReader] Rendition displayed', 'color:blue;')

          // Overriding the needsSnap function in epubjs `snap.js` to fix a bug with scrollLeft being a decimal
          reader.rendition.manager.snapper.needsSnap = function () {
            let left = Math.round(this.scrollLeft)
            let snapWidth = this.layout.pageWidth * this.layout.divisor
            return left % snapWidth !== 0
          }
        })

        reader.rendition.on('rendered', (section, view) => {
          this.applyTheme()
          console.log('%c [EpubReader] Rendition rendered', 'color:red;', section, view)
        })

        // set up event listeners
        reader.rendition.on('relocated', reader.relocated)

        reader.rendition.on('displayError', (err) => {
          console.log('[EpubReader] Display error', err)
        })

        reader.rendition.on('touchstart', (event) => {
          this.$emit('touchstart', event)
        })
        reader.rendition.on('touchend', (event) => {
          this.$emit('touchend', event)
        })

        // Locations not cached and not needed for the display target above
        if (!reader.book.locations.length()) {
          this.generateLocations()
        }

        // One display lands short of a place deep in a long section - displayTarget repeats it until the page shows the place
        console.log(`[EpubReader] Displaying cfi ${displayCfi}`)
        this.currentLocationCfi = displayCfi
        this.displayTarget(displayCfi)
          .then((reached) => {
            this.inittingDisplay = false
            this.currentLocationCfi = this.displayedLocation()?.start?.cfi || displayCfi
            this.updateDisplayedProgress()
            this.logResume(`Opened: target ${displayCfi} ${reached ? 'reached' : 'NOT reached'}, displayed ${this.describeDisplayedLocation()}`)
            if (!reached && resumeProgress) {
              // Pages turned from here are not saved until past the saved place (see relocated)
              console.error(`[EpubReader] Failed to open the saved position ${displayCfi}`)
              this.resumeGuardProgress = resumeProgress
              this.$toast.error(this.$getString('ToastEbookResumeFailed', [Math.round(resumeProgress * 100)]))
            }
          })
          .catch((error) => {
            // Saved location points into a section that no longer loads - fall
            // back to the first resolvable spine item instead of a blank reader
            console.error(`[EpubReader] Failed to display ${displayCfi}`, error)
            const firstValidSection = reader.book.spine.spineItems.find((section) => section.href && section.linear !== false)
            if (!firstValidSection) return
            this.currentLocationCfi = firstValidSection.href
            reader.rendition.display(firstValidSection.href).then(() => {
              this.inittingDisplay = false
              if (resumeProgress) {
                this.resumeGuardProgress = resumeProgress
                this.$toast.error(this.$getString('ToastEbookResumeFailed', [Math.round(resumeProgress * 100)]))
              }
            })
          })
      })
    },
    applyTheme() {
      if (!this.rendition) return
      this.rendition.getContents().forEach((c) => {
        c.addStylesheetRules(this.themeRules)
      })
    },
    async screenOrientationChange() {
      if (this.isRefreshingUI) return
      this.isRefreshingUI = true
      const windowWidth = window.innerWidth
      this.refreshUI()

      // Window width does not always change right away. Wait up to 250ms for a change.
      // iPhone 10 on iOS 16 took between 100 - 200ms to update when going from portrait to landscape
      //   but landscape to portrait was immediate
      for (let i = 0; i < 5; i++) {
        await new Promise((resolve) => setTimeout(resolve, 50))
        if (window.innerWidth !== windowWidth) {
          this.refreshUI()
          break
        }
      }

      this.isRefreshingUI = false
    },
    /**
     * Fit the rendition to the window (orientation, toolbar and status bar,
     * audio player). epub.js clears the views on a resize and displays the
     * last reported place again, landing pages short of it in a long section,
     * and that page would be saved - every tap showing the toolbar moved the
     * book back. The page shown before is turned to again and checked, the
     * places passed on the way are not saved.
     */
    async refreshUI() {
      if (!this.rendition?.resize) return
      this.resizeGeneration++
      if (!this.resizeAnchorCfi && !this.inittingDisplay) this.resizeAnchorCfi = this.seekingCfi || this.displayedLocation()?.start?.cfi || null
      const anchor = this.resizeAnchorCfi
      if (anchor) this.suppressRelocationSave = true
      this.rendition.resize(window.innerWidth, window.innerHeight - this.readerHeightOffset)
      // A resize while turning back after the previous one is handled by that call
      if (!anchor || this.resizeSettling) return

      this.resizeSettling = true
      let generation
      do {
        generation = this.resizeGeneration
        try {
          // Queued after the display epub.js starts for the resize
          await this.displayTarget(anchor)
        } catch (error) {
          console.error(`[EpubReader] Failed to display ${anchor} after a resize`, error)
        }
      } while (generation !== this.resizeGeneration)
      this.resizeSettling = false
      this.resizeAnchorCfi = null
      this.suppressRelocationSave = false
      this.currentLocationCfi = this.displayedLocation()?.start?.cfi || this.currentLocationCfi
      // Paged anew: the slider preview is the page shown now
      if (this.previewCfi) this.previewCfi = this.displayedLocation()?.start?.cfi || this.previewCfi
      this.updateDisplayedProgress()
    }
  },
  mounted() {
    this.initEpub()

    if (screen.orientation) {
      // Not available on ios
      screen.orientation.addEventListener('change', this.screenOrientationChange)
    } else {
      document.addEventListener('orientationchange', this.screenOrientationChange)
    }
    window.addEventListener('resize', this.screenOrientationChange)
  },
  beforeDestroy() {
    this.book?.destroy()

    if (screen.orientation) {
      // Not available on ios
      screen.orientation.removeEventListener('change', this.screenOrientationChange)
    } else {
      document.removeEventListener('orientationchange', this.screenOrientationChange)
    }
    window.removeEventListener('resize', this.screenOrientationChange)
  }
}
</script>

<style>
#epub-frame {
  height: calc(100% - 32px);
  max-height: calc(100% - 32px);
  overflow: hidden;
}
.reader-player-open #epub-frame {
  height: calc(100% - 132px);
  max-height: calc(100% - 132px);
  overflow: hidden;
}
</style>
