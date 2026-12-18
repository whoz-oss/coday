# Code

How we write code. These principles hold in every language and every module.

## Fight complexity

Complexity is whatever makes code hard to understand or to change. It shows as a change that touches many places, as
too much to know before changing anything, and as not knowing what a change will affect. It grows by small steps,
so no step is neutral: working code is not enough, each change should leave the design at least as clear as it was.

## Deep modules, hidden details

- A module (a class, a package, a service) offers a **simple interface over a substantial implementation**. What the
  caller must learn is small compared to what the module does for it.
- **Hide what is internal**: data structures, storage, protocols, frameworks, the order in which things must happen.
  If changing the implementation forces callers to change, the abstraction leaks.
- **Speak at the caller's level.** An interface uses the caller's concepts, not the implementation's. Each layer
  offers a different abstraction from the one below it; a layer that only passes calls through has no reason to exist.
- **Pull complexity down.** A difficulty is better solved once inside the module than by every caller.
- **Reduce the error cases.** Prefer operations that have a natural meaning in edge cases; handle the remaining
  errors explicitly, at the level that can do something about them.

## The domain at the centre

- The **domain core is object-oriented**: objects hold their data and the behaviour that keeps it valid. Invariants
  are enforced by the objects, not by their callers. No passive data with the logic scattered in services.
- **Hexagonal architecture**: the domain depends on nothing technical. It states what it needs and what it offers as
  ports, in its own terms. Adapters (HTTP, persistence, model providers, external systems) implement them at the
  edges. Dependencies always point towards the domain.
- Code uses the names of the product concepts. One concept, one name, in the code as in the product.

## SOLID, in service of depth

One reason to change per unit. Extend by adding implementations rather than editing working ones. An implementation
honours the whole contract of its interface. Interfaces are small and shaped by their clients. Depend on abstractions
owned by the code that uses them.

These rules serve simplicity. When they would produce shallow classes, or an interface that hides nothing, prefer the
deeper module.

## Model and code in dialogue

- The model guides the code, and the code tests the model. When the implementation shows that a concept is wrong,
  missing or awkward, fix the model rather than work around it.
- A workaround for a modelling problem is a debt: name it where it lives.
- For an important interface, consider at least two designs before choosing one.

## Readable by the next person

- Names are precise and consistent; a vague name is a sign of an unclear design.
- Comments say what the code cannot: why, the contract of an interface, a constraint that is not obvious. Write the
  interface comment before the implementation.
- Follow the pattern already in place. To change it, propose it and change it everywhere, not in one place.
- Composition over inheritance, immutable data by default, and no generality before a second real use.
