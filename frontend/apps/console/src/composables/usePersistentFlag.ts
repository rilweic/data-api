import { ref } from 'vue'

export function usePersistentFlag(key: string) {
  const value = ref(localStorage.getItem(key) === '1')

  function toggle() {
    value.value = !value.value
    localStorage.setItem(key, value.value ? '1' : '0')
  }

  return { value, toggle }
}
