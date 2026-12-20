import { createElement } from 'react';
import { renderToStaticMarkup } from 'react-dom/server';
import { defineConfig } from 'vite';
import { publicPages } from './src/public-pages.tsx';

export default defineConfig(({ mode }) => ({
  build: { rolldownOptions: { input: [
    ...Object.keys(publicPages), ...(mode === 'inactive' ? [] : ['delete-account.html']),
  ] } },
  plugins: [{
    name: 'hibi-public-pages',
    transformIndexHtml: {
      order: 'post',
      handler(html, context) {
        const page = Object.entries(publicPages).find(([name]) => context.filename.endsWith(`/${name}`))?.[1];
        if (!page) return html;
        return {
          html: html.replace('<!-- public-page -->', renderToStaticMarkup(createElement(page, { portal: mode !== 'inactive' }))),
          tags: [{ tag: 'link', attrs: { rel: 'stylesheet', href: '/site.css' }, injectTo: 'head' }],
        };
      },
    },
  }],
}));
