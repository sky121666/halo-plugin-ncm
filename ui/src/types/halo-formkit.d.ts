import type { FormKitInputs } from '@formkit/inputs'

declare module '@formkit/inputs' {
  interface FormKitInputProps<Props extends FormKitInputs<Props>> {
    switch: {
      type: 'switch'
      value?: boolean
      onValue?: unknown
      offValue?: unknown
    }
    roleSelect: {
      type: 'roleSelect'
      value?: string | string[]
      multiple?: boolean
    }
    musicCornerPicker: {
      type: 'musicCornerPicker'
      value?: 'bottom-left' | 'bottom-right'
      viewport?: 'wide' | 'compact'
    }
  }
}
