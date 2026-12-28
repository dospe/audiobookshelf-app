import { Dialog } from '@capacitor/dialog'
import { AbsDownloader } from '@/plugins/capacitor'
import cellularPermissionHelpers from '@/mixins/cellularPermissionHelpers'

const PAGE_SIZE = 100
// Stop when the server keeps failing instead of trying every remaining book
const MAX_FAILURES_IN_A_ROW = 3

// Shared by all component instances, queueing goes on after the component is gone
let isQueueing = false

/** Downloads every ebook of the current library filter for offline reading (Android) */
export default {
  mixins: [cellularPermissionHelpers],
  methods: {
    async downloadLibraryEbooks(selectedFolder = null) {
      if (isQueueing) return
      isQueueing = true
      try {
        const folder = selectedFolder || (await this.pickEbookDownloadFolder())
        // No folder yet: the folder modal is open and calls back with one
        if (!folder) return
        if (!(await this.checkCellularPermission('download'))) return

        this.$toast.info(this.$strings.MessagePreparingEbookDownloads)
        const { books, skippedWithAudio } = await this.findEbooksToDownload()
        if (await this.confirmEbookDownload(books, skippedWithAudio, folder)) {
          await this.queueEbookDownloads(books, folder)
        }
      } catch (error) {
        console.error('Failed to download the library ebooks', error)
        this.$toast.error(error.message || 'Unknown error')
      } finally {
        isQueueing = false
      }
    },
    async pickEbookDownloadFolder() {
      const folders = ((await this.$db.getLocalFolders()) || []).filter((lf) => lf.mediaType === 'book')
      if (!folders.length) return { id: 'internal-book', name: this.$strings.LabelInternalAppStorage }
      if (folders.length === 1 && folders[0].id === 'internal-book') return folders[0]
      this.$store.commit('globals/showSelectLocalFolderModal', {
        mediaType: 'book',
        callback: (folder) => this.downloadLibraryEbooks(folder)
      })
      return null
    },
    async findEbooksToDownload() {
      const libraryId = this.$store.state.libraries.currentLibraryId
      const filter = this.$store.getters['user/getUserSetting']('mobileFilterBy')
      const downloaded = new Set((await this.$db.getLocalLibraryItems('book')).map((lli) => lli.libraryItemId))

      const books = []
      let skippedWithAudio = 0
      let total = 0
      let page = 0
      do {
        const params = new URLSearchParams()
        if (filter && filter !== 'all') params.set('filter', filter)
        params.set('limit', PAGE_SIZE)
        params.set('page', page)
        params.set('minified', 1)
        const payload = await this.$nativeHttp.get(`/api/libraries/${libraryId}/items?${params.toString()}`)
        if (!payload?.results?.length) break

        for (const item of payload.results) {
          const media = item.media || {}
          if (item.isMissing || item.isInvalid || !(media.ebookFormat || media.ebookFile)) continue
          if (downloaded.has(item.id) || this.$store.getters['globals/getDownloadItem'](item.id)) continue
          // Downloading a book takes all of its files, so audiobooks are left out
          if (media.numTracks) skippedWithAudio++
          else books.push(item)
        }
        total = payload.total
        page++
      } while (page * PAGE_SIZE < total)

      return { books, skippedWithAudio }
    },
    async confirmEbookDownload(books, skippedWithAudio, folder) {
      const skipped = skippedWithAudio ? this.$getString('MessageDownloadEbooksSkippedAudio', [skippedWithAudio]) : ''
      if (!books.length) {
        this.$toast.info([this.$strings.MessageNoEbooksToDownload, skipped].filter(Boolean).join(' '))
        return false
      }
      const size = books.reduce((total, item) => total + (item.size || 0), 0)
      const message = this.$getString('MessageDownloadEbooksConfirm', [books.length, this.$bytesPretty(size), folder.name])
      const { value } = await Dialog.confirm({
        title: this.$strings.HeaderConfirm,
        message: [message, skipped].filter(Boolean).join('\n')
      })
      return value
    },
    async queueEbookDownloads(books, folder) {
      // Changes when the downloads are cancelled from the notification
      const getCancelCount = async () => (await AbsDownloader.getCancelAllCount()).value
      const cancelCount = await getCancelCount()

      let queued = 0
      let failuresInARow = 0
      let lastError = null
      for (const book of books) {
        if ((await getCancelCount()) !== cancelCount) return
        const response = await AbsDownloader.downloadLibraryItem({ libraryItemId: book.id, localFolderId: folder.id })
        if (response?.error) {
          lastError = response.error
          if (++failuresInARow >= MAX_FAILURES_IN_A_ROW) break
        } else {
          queued++
          failuresInARow = 0
        }
      }

      if (lastError) this.$toast.error(lastError)
      this.$toast.info(this.$getString('MessageDownloadsQueued', [queued, books.length]))
    }
  }
}
