import { mount } from 'svelte';
import Spectrum from './Spectrum.svelte';
import '../style.css';

mount(Spectrum, {
  target: document.getElementById('app')!
});
