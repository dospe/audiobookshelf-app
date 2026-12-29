<template>
  <div class="px-4 pt-2 pb-1 bg-bg text-fg">
    <p class="text-xs text-center truncate">{{ label }}</p>
    <input type="range" class="position-slider w-full h-8" :aria-label="$strings.LabelEbookPosition" :aria-valuetext="label" :min="min" :max="max" step="1" :value="shownValue" :disabled="disabled" @input="dragged" @change="released" />
  </div>
</template>

<script>
/**
 * Slider to move through the open book. The book is turned once the thumb is
 * released, while dragging only the label follows. The unit of the value is up
 * to the reader (a page number, a per mille of the book).
 */
export default {
  props: {
    value: {
      type: Number,
      default: 0
    },
    min: {
      type: Number,
      default: 0
    },
    max: {
      type: Number,
      default: 1000
    },
    disabled: Boolean,
    /** Text above the slider for a value */
    labelFor: {
      type: Function,
      required: true
    },
    /** Turns the book to a value, may return a promise */
    seek: {
      type: Function,
      required: true
    }
  },
  data() {
    return {
      // The value under the thumb while dragging and while the book is turning to it
      pendingValue: null,
      seekCount: 0
    }
  },
  computed: {
    shownValue() {
      return this.pendingValue === null ? this.value : this.pendingValue
    },
    label() {
      return this.labelFor(this.shownValue)
    }
  },
  methods: {
    dragged(e) {
      this.pendingValue = Number(e.target.value)
    },
    async released(e) {
      const value = Number(e.target.value)
      const seek = ++this.seekCount
      this.pendingValue = value
      try {
        await this.seek(value)
      } catch (error) {
        console.error('[PositionSlider] Failed to seek', error)
      }
      // A later release is still turning the book
      if (seek === this.seekCount) this.pendingValue = null
    }
  }
}
</script>

<style scoped>
.position-slider {
  -webkit-appearance: none;
  appearance: none;
  background: transparent;
  cursor: pointer;
}
.position-slider:focus {
  outline: none;
}
.position-slider:disabled {
  opacity: 0.4;
}

/* chromium */
.position-slider::-webkit-slider-runnable-track {
  background-color: rgb(var(--color-fg) / 0.25);
  border-radius: 9999px;
  height: 0.375rem;
}
.position-slider::-webkit-slider-thumb {
  -webkit-appearance: none;
  appearance: none;
  margin-top: -0.5625rem;
  border-radius: 9999px;
  background-color: rgb(var(--color-fg));
  height: 1.5rem;
  width: 1.5rem;
}

/* firefox */
.position-slider::-moz-range-track {
  background-color: rgb(var(--color-fg) / 0.25);
  border-radius: 9999px;
  height: 0.375rem;
}
.position-slider::-moz-range-thumb {
  border: none;
  border-radius: 9999px;
  background-color: rgb(var(--color-fg));
  height: 1.5rem;
  width: 1.5rem;
}
</style>
