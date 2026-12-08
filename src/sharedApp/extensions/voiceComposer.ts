import type { AppExtensions } from '@ui/app/extensions';
import VoiceComposerLauncher from './VoiceComposerLauncher.vue';
import ComposerDictation from './ComposerDictation.vue';

export const voiceComposerExtensions = {
  'composer.launcher': [{ id: 'voice-composer', component: VoiceComposerLauncher }],
  'composer.inputSources': [{ id: 'voice-composer-dictation', component: ComposerDictation }],
} satisfies AppExtensions;
