// SPDX-License-Identifier: PolyForm-Noncommercial-1.0.0
// Copyright (c) 2026 Aryalleh (https://github.com/Aryalleh)
// Required Notice: keep this header in all copies. Noncommercial use only; see LICENSE and NOTICE. [id: 43dbbc17-4491-48dc-976a-36292b4f70ad]
// Builds public/download.css for the landing page (public/download.html).
// Run: npm run build:landing
module.exports = {
  content: [__dirname + '/../public/download.html'],
  theme: {
    extend: {
      colors: {
        night: { DEFAULT: '#07080F', 900: '#0B0C18', 800: '#12142A' },
        popcorn: { DEFAULT: '#FF9F1C', 300: '#FFC061', 500: '#FF7A18' },
      },
      fontFamily: {
        sans: ['Inter', 'Vazirmatn', 'ui-sans-serif', 'system-ui', 'sans-serif'],
        fa: ['Vazirmatn', 'Inter', 'ui-sans-serif', 'system-ui', 'sans-serif'],
      },
    },
  },
};
