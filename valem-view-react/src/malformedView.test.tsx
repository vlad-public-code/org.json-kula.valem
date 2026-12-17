import { describe, expect, it, vi } from 'vitest';
import { render, screen } from '@testing-library/react';
import { ViewRenderer } from './ViewRenderer';
import type { ViewDefinition } from './types';

/*
 * A viewDefinition an LLM wrote as a bare root component ({type:'panel', children:[...]}) has no
 * `views` array. That used to throw inside ViewRenderer and, with no error boundary, unmount the
 * whole app (gray screen, menus gone). It must now cost only the view's own panel.
 */

const base = { modelId: 'm', state: {}, meta: {}, onMutate: async () => {} };

describe('ViewRenderer with a malformed viewDefinition', () => {
  it('shows an empty-view notice when `views` is missing', () => {
    const bad = { type: 'panel', title: 'Car', children: [] } as unknown as ViewDefinition;
    render(
      <div>
        <nav data-testid="menu">menu</nav>
        <ViewRenderer {...base} viewDef={bad} />
      </div>,
    );
    expect(screen.getByTestId('view-empty')).toBeTruthy();
    expect(screen.getByTestId('menu')).toBeTruthy();
  });

  it('shows an empty-view notice when `views` is empty', () => {
    render(<ViewRenderer {...base} viewDef={{ views: [] } as unknown as ViewDefinition} />);
    expect(screen.getByTestId('view-empty')).toBeTruthy();
  });

  it('contains a render-time throw to the view panel, leaving siblings mounted', () => {
    const spy = vi.spyOn(console, 'error').mockImplementation(() => {});
    // A `components` value that is not an array throws while the tree renders.
    const bad = {
      views: [{ id: 'main', components: { not: 'an array' } }],
      defaultView: 'main',
    } as unknown as ViewDefinition;
    render(
      <div>
        <nav data-testid="menu">menu</nav>
        <ViewRenderer {...base} viewDef={bad} />
      </div>,
    );
    expect(screen.getByTestId('view-error')).toBeTruthy();
    expect(screen.getByTestId('menu')).toBeTruthy();
    spy.mockRestore();
  });
});
