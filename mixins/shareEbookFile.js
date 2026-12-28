import { AbsDownloader } from '@/plugins/capacitor'
import cellularPermissionHelpers from '@/mixins/cellularPermissionHelpers'

/** "Share file" and "Open in another app" for an ebook file (Android) */
export default {
  mixins: [cellularPermissionHelpers],
  data() {
    return {
      sharingEbookFile: false
    }
  },
  computed: {
    shareEbookMenuItems() {
      return [
        { text: this.$strings.LabelShareFile, value: 'share', icon: 'share' },
        { text: this.$strings.LabelOpenInAnotherApp, value: 'openWith', icon: 'open_in_new' }
      ]
    }
  },
  methods: {
    /**
     * @param {Object} payload - AbsDownloader.shareEbookFile options
     * @param {boolean} needsDownload - there is no downloaded copy, the file comes from the server
     * @param {Function} [beforeShare] - runs once downloading is allowed, while the app is still in front
     */
    async shareEbookFile(payload, needsDownload = false, beforeShare = null) {
      if (this.sharingEbookFile) return
      this.sharingEbookFile = true
      try {
        if (needsDownload) {
          if (!(await this.checkCellularPermission('download'))) return
          this.$toast.info(this.$strings.MessageDownloading)
        }
        if (beforeShare) await beforeShare()
        const response = await AbsDownloader.shareEbookFile(payload)
        if (response?.error) {
          this.$toast.error(this.$getString('MessageShareFileFailed', [response.error]))
        }
      } catch (error) {
        console.error('Failed to share ebook file', error)
        this.$toast.error(this.$getString('MessageShareFileFailed', [error.message]))
      } finally {
        this.sharingEbookFile = false
      }
    }
  }
}
