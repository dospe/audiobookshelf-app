<template>
  <div class="w-full my-2">
    <div class="w-full bg-primary px-4 py-2 flex items-center" :class="showFiles ? 'rounded-t-md' : 'rounded-md'" @click.stop="clickBar">
      <p class="pr-2">{{ $strings.HeaderEbookFiles }}</p>
      <div class="h-6 w-6 rounded-full bg-fg/10 flex items-center justify-center">
        <span class="text-xs font-mono">{{ ebookFiles.length }}</span>
      </div>
      <div class="flex-grow" />
      <div class="h-10 w-10 rounded-full flex justify-center items-center duration-500" :class="showFiles ? 'transform rotate-180' : ''">
        <span class="material-symbols text-3xl">arrow_drop_down</span>
      </div>
    </div>
    <transition name="slide">
      <div class="w-full" v-show="showFiles">
        <table class="text-sm tracksTable">
          <tr>
            <th class="text-left px-4">{{ $strings.LabelFilename }}</th>
            <th class="text-left px-4 w-16">{{ $strings.LabelRead }}</th>
            <th v-if="canShare || (!isLocal && userCanUpdate && !libraryIsAudiobooksOnly)" class="text-center w-16"></th>
          </tr>
          <template v-for="file in ebookFiles">
            <tables-ebook-files-table-row :key="file.path" :libraryItemId="libraryItemId" :file="file" :canShare="canShare" :isLocal="isLocal" @read="readEbook" @more="showMore" />
          </template>
        </table>
      </div>
    </transition>

    <modals-dialog v-model="showMoreMenu" :items="moreMenuItems" @action="moreMenuAction" />
  </div>
</template>

<script>
import { AbsDownloader } from '@/plugins/capacitor'
import shareEbookFileMixin from '@/mixins/shareEbookFile'

export default {
  mixins: [shareEbookFileMixin],
  props: {
    libraryItem: {
      type: Object,
      default: () => {}
    }
  },
  data() {
    return {
      processing: false,
      showFiles: false,
      showMoreMenu: false,
      moreMenuItems: [],
      selectedFile: null
    }
  },
  computed: {
    libraryItemId() {
      return this.libraryItem.id
    },
    isLocal() {
      return !!this.libraryItem.isLocal
    },
    ebookFiles() {
      if (this.isLocal) return this.localEbookFiles
      return (this.libraryItem.libraryFiles || []).filter((lf) => lf.fileType === 'ebook')
    },
    localEbookFiles() {
      // A downloaded item has no server file list, only the one downloaded ebook
      const ebookFile = this.libraryItem.media?.ebookFile
      const localFile = ebookFile && this.libraryItem.localFiles?.find((lf) => lf.id === ebookFile.localFileId)
      if (!localFile) return []
      return [{ ino: ebookFile.ino, path: localFile.id, isSupplementary: false, metadata: { filename: localFile.filename } }]
    },
    userCanUpdate() {
      return this.$store.getters['user/getUserCanUpdate']
    },
    libraryIsAudiobooksOnly() {
      return this.$store.getters['libraries/getLibraryIsAudiobooksOnly']
    },
    canShare() {
      // A downloaded file can be shared without being connected to a server
      return this.$platform === 'android' && (this.isLocal || this.$store.getters['user/getUserCanDownload'])
    }
  },
  methods: {
    moreMenuAction(action) {
      this.showMoreMenu = false
      if (action === 'updateStatus') {
        this.updateEbookStatus()
      } else if (action === 'share' || action === 'openWith') {
        this.shareFile(this.selectedFile, action === 'openWith')
      }
    },
    showMore({ file, items }) {
      this.showMoreMenu = true
      this.selectedFile = file
      this.moreMenuItems = items
    },
    readEbook(fileIno) {
      if (this.isLocal) {
        this.$store.commit('showReader', { libraryItem: this.libraryItem, keepProgress: true })
      } else {
        this.$store.commit('showReader', { libraryItem: this.libraryItem, keepProgress: false, fileId: fileIno })
      }
    },
    clickBar() {
      this.showFiles = !this.showFiles
    },
    shareFile(file, openWith) {
      const localLibraryItem = this.isLocal ? this.libraryItem : this.libraryItem.localLibraryItem
      // The downloaded copy is used when there is one, otherwise the file comes from the server
      const isDownloaded = localLibraryItem?.media?.ebookFile?.ino === file.ino
      const payload = {
        libraryItemId: this.isLocal ? '' : this.libraryItemId,
        localLibraryItemId: localLibraryItem?.id || '',
        fileIno: file.ino,
        filename: file.metadata.filename,
        openWith
      }
      this.shareEbookFile(payload, !isDownloaded, this.keepForOffline)
    },
    async keepForOffline() {
      // Sharing also downloads the book so it is there offline. Not for a book with audio, that would download the whole audiobook
      if (this.isLocal || this.libraryItem.localLibraryItem || this.libraryItem.media?.tracks?.length) return
      if (this.$store.getters['globals/getDownloadItem'](this.libraryItemId)) return
      try {
        const response = await AbsDownloader.downloadLibraryItem({ libraryItemId: this.libraryItemId })
        if (response?.error) this.$toast.error(response.error)
      } catch (error) {
        // The file is still shared when keeping it fails
        console.error('Failed to download the shared book', error)
      }
    },
    updateEbookStatus() {
      this.processing = true
      this.$nativeHttp
        .patch(`/api/items/${this.libraryItemId}/ebook/${this.selectedFile.ino}/status`)
        .then(() => {
          this.$toast.success('Ebook updated')
        })
        .catch((error) => {
          console.error('Failed to update ebook', error)
          this.$toast.error('Failed to update ebook')
        })
        .finally(() => {
          this.processing = false
        })
    }
  },
  mounted() {}
}
</script>
