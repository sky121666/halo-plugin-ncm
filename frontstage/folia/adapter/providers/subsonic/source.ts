import type { HaloSourcePolicy } from '../../haloSourcePolicy';

// The Subsonic source's label in the built-in source list.
export default {
    id: 'subsonic',
    about: { order: 20, name: 'OpenSubsonic' },
} satisfies HaloSourcePolicy;
