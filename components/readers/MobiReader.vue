<template>
  <div class="mobi-ebook-viewer w-full relative" @scroll.passive="updateScrollRatio">
    <div class="absolute overflow-hidden left-0 top-0 w-screen max-w-screen m-auto z-10 border border-black border-opacity-20 shadow-md bg-white">
      <iframe title="html-viewer" class="w-full overflow-hidden"> Loading </iframe>
    </div>
  </div>
</template>

<script>
import MobiParser from '@/assets/ebooks/mobi.js'
import HtmlParser from '@/assets/ebooks/htmlParser.js'
import defaultCss from '@/assets/ebooks/basic.js'
import TTSPlayer from '@/mixins/ttsPlayer'

export default {
  mixins: [TTSPlayer],
  props: {
    url: String,
    libraryItem: {
      type: Object,
      default: () => {}
    }
  },
  data() {
    return {
      contentReady: false,
      // Scroll position as a ratio of the scrollable height
      scrollRatio: 0
    }
  },
  computed: {
    /** Position slider: per mille of the scrolled text. The reader saves no reading position. */
    seekState() {
      if (!this.contentReady) return null
      return { ready: true, min: 0, max: 1000, value: Math.round(this.scrollRatio * 1000) }
    }
  },
  methods: {
    maxScrollTop() {
      return Math.max(0, this.$el.scrollHeight - this.$el.clientHeight)
    },
    updateScrollRatio() {
      const maxTop = this.maxScrollTop()
      this.scrollRatio = maxTop ? Math.max(0, Math.min(1, this.$el.scrollTop / maxTop)) : 0
    },
    seekLabel(value) {
      return `${Math.round(value / 10)}%`
    },
    seekTo(value) {
      this.$el.scrollTop = (this.maxScrollTop() * value) / 1000
      this.updateScrollRatio()
    },
    /** Taps in the book happen inside the iframe - passed on so they show the toolbar */
    forwardTouchEvents(doc) {
      doc.addEventListener('touchstart', (event) => this.$emit('touchstart', event), { passive: true })
      doc.addEventListener('touchend', (event) => this.$emit('touchend', event), { passive: true })
    },
    /**
     * TTS hook: paragraphs from the rendered book iframe. The whole book is
     * a single document, so there is only one unit and no ttsAdvanceUnit.
     * Paragraph `ref` is the element, used for scroll position and follow.
     */
    ttsCollectParagraphs() {
      const iframe = document.getElementsByTagName('iframe')[0]
      return this.ttsCollectHtmlParagraphs(iframe?.contentDocument?.body)
    },
    /** TTS hook: start from the first paragraph visible at the current scroll position */
    ttsStartIndex(paragraphs) {
      const scrollTop = this.$el?.scrollTop || 0
      const startIndex = paragraphs.findIndex((p) => {
        const rect = p.ref?.getBoundingClientRect?.()
        return rect && rect.bottom > scrollTop
      })
      return Math.max(0, startIndex)
    },
    /** Native TTS hook: the whole book is one chapter; location is the paragraph index */
    ttsExtractBook() {
      const iframe = document.getElementsByTagName('iframe')[0]
      const paragraphs = this.ttsCollectHtmlParagraphs(iframe?.contentDocument?.body)
      this.ttsNativeElements = paragraphs.map((p) => p.ref)
      if (!paragraphs.length) return { ebookFormat: 'mobi', chapters: [] }
      return {
        ebookFormat: 'mobi',
        chapters: [
          {
            title: '',
            startLocation: '',
            paragraphs: paragraphs.map((p, index) => ({ text: p.text, location: String(index), chars: p.text.length }))
          }
        ]
      }
    },
    /** Native TTS hook: start from the paragraph at the current scroll position */
    ttsNativeStartPosition() {
      const paragraphs = (this.ttsNativeElements || []).map((ref) => ({ ref }))
      return { chapterIndex: 0, paragraphIndex: this.ttsStartIndex(paragraphs) }
    },
    /** Native TTS hook: scroll along with the spoken paragraph */
    ttsNativeFollow(event) {
      const el = this.ttsNativeElementAt(event.paragraphIndex)
      if (el) this.ttsFollowParagraph({ ref: el })
    },
    /**
     * Paragraph element for a native paragraph index. The elements are
     * collected on demand when the reader attached to a session started
     * before it opened (same collection order as ttsExtractBook).
     */
    ttsNativeElementAt(index) {
      if (!(index >= 0)) return null
      if (!this.ttsNativeElements) {
        const iframe = document.getElementsByTagName('iframe')[0]
        const paragraphs = this.ttsCollectHtmlParagraphs(iframe?.contentDocument?.body)
        if (!paragraphs.length) return null
        this.ttsNativeElements = paragraphs.map((p) => p.ref)
      }
      return this.ttsNativeElements[index] || null
    },
    /** TTS hook: whether the paragraph element overlaps the visible part of the scrolled document */
    ttsIsParagraphVisible(paragraph) {
      const el = paragraph.ref?.getBoundingClientRect ? paragraph.ref : this.ttsNativeElementAt(paragraph.paragraphIndex ?? Number(paragraph.location))
      const rect = el?.getBoundingClientRect?.()
      if (!rect || !this.$el) return null
      const viewTop = this.$el.scrollTop
      const viewBottom = viewTop + this.$el.clientHeight
      return rect.bottom > viewTop && rect.top < viewBottom
    },
    /** TTS hook: a "page" is one screen of the scrolled document */
    ttsEstimatePageChars() {
      const iframe = document.getElementsByTagName('iframe')[0]
      const docHeight = iframe?.contentDocument?.body?.scrollHeight || 0
      const viewHeight = this.$el?.clientHeight || 0
      if (!docHeight || !viewHeight) return 0
      const totalChars = this.ttsCollectHtmlParagraphs(iframe?.contentDocument?.body).reduce((sum, p) => sum + p.text.length, 0)
      return Math.round(totalChars / Math.max(1, docHeight / viewHeight))
    },
    /** TTS hook: scroll by screens for the rewind/forward buttons */
    async ttsTurnPages(delta) {
      if (!this.$el) return
      const maxTop = Math.max(0, this.$el.scrollHeight - this.$el.clientHeight)
      const top = Math.max(0, Math.min(maxTop, this.$el.scrollTop + delta * this.$el.clientHeight))
      this.$el.scrollTo({ top, behavior: 'auto' })
    },
    /** TTS hook: scroll the spoken paragraph into view */
    ttsFollowParagraph(paragraph) {
      const rect = paragraph.ref?.getBoundingClientRect?.()
      if (!rect || !this.$el) return
      const viewTop = this.$el.scrollTop
      const viewBottom = viewTop + this.$el.clientHeight
      if (rect.top < viewTop || rect.top > viewBottom - 40) {
        this.$el.scrollTo({ top: Math.max(0, rect.top - 16), behavior: 'smooth' })
      }
    },
    addHtmlCss() {
      let iframe = document.getElementsByTagName('iframe')[0]
      if (!iframe) return
      let doc = iframe.contentDocument
      if (!doc) return
      let style = doc.createElement('style')
      style.id = 'default-style'
      style.textContent = defaultCss
      doc.head.appendChild(style)
    },
    handleIFrameHeight(iFrame) {
      const isElement = (obj) => !!(obj && obj.nodeType === 1)

      var body = iFrame.contentWindow.document.body,
        html = iFrame.contentWindow.document.documentElement
      iFrame.height = Math.max(body.scrollHeight, body.offsetHeight, html.clientHeight, html.scrollHeight, html.offsetHeight) * 2

      setTimeout(() => {
        let lastchild = body.lastElementChild
        let lastEle = body.lastChild

        let itemAs = body.querySelectorAll('a')
        let itemPs = body.querySelectorAll('p')
        let lastItemA = itemAs[itemAs.length - 1]
        let lastItemP = itemPs[itemPs.length - 1]
        let lastItem
        if (isElement(lastItemA) && isElement(lastItemP)) {
          if (lastItemA.clientHeight + lastItemA.offsetTop > lastItemP.clientHeight + lastItemP.offsetTop) {
            lastItem = lastItemA
          } else {
            lastItem = lastItemP
          }
        }

        if (!lastchild && !lastItem && !lastEle) return
        if (lastEle.nodeType === 3 && !lastchild && !lastItem) return

        let nodeHeight = 0
        if (lastEle.nodeType === 3 && document.createRange) {
          let range = document.createRange()
          range.selectNodeContents(lastEle)
          if (range.getBoundingClientRect) {
            let rect = range.getBoundingClientRect()
            if (rect) {
              nodeHeight = rect.bottom - rect.top
            }
          }
        }
        var lastChildHeight = isElement(lastchild) ? lastchild.clientHeight + lastchild.offsetTop : 0
        var lastEleHeight = isElement(lastEle) ? lastEle.clientHeight + lastEle.offsetTop : 0
        var lastItemHeight = isElement(lastItem) ? lastItem.clientHeight + lastItem.offsetTop : 0
        iFrame.height = Math.max(lastChildHeight, lastEleHeight, lastItemHeight) + 100 + nodeHeight
      }, 500)
    },
    async initMobi() {
      // Fetch mobi file as blob
      // TODO: Handle JWT auth refresh
      var buff = await this.$axios.$get(this.url, {
        responseType: 'blob'
      })
      var reader = new FileReader()
      reader.onload = async (event) => {
        var file_content = event.target.result

        let mobiFile = new MobiParser(file_content)

        let content = await mobiFile.render()
        let htmlParser = new HtmlParser(new DOMParser().parseFromString(content.outerHTML, 'text/html'))
        var anchoredDoc = htmlParser.getAnchoredDoc()

        let iFrame = document.getElementsByTagName('iframe')[0]
        iFrame.contentDocument.body.innerHTML = anchoredDoc.documentElement.outerHTML

        // Add css
        let style = iFrame.contentDocument.createElement('style')
        style.id = 'default-style'
        style.textContent = defaultCss
        iFrame.contentDocument.head.appendChild(style)

        this.handleIFrameHeight(iFrame)
        this.forwardTouchEvents(iFrame.contentDocument)
        this.contentReady = true

        // A read aloud session of this book still running or paused in the
        // background - open at the spoken paragraph
        const session = await this.ttsNativeSessionState
        const el = session ? this.ttsNativeElementAt(session.paragraphIndex ?? Number(session.location)) : null
        if (el) this.ttsFollowParagraph({ ref: el })
      }
      reader.readAsArrayBuffer(buff)
    }
  },
  mounted() {
    this.initMobi()
  }
}
</script>

<style>
.mobi-ebook-viewer {
  height: calc(100% - 32px);
  max-height: calc(100% - 32px);
  overflow-x: hidden;
  overflow-y: auto;
}
.reader-player-open .mobi-ebook-viewer {
  height: calc(100% - 132px);
  max-height: calc(100% - 132px);
  overflow-x: hidden;
  overflow-y: auto;
}
</style>
